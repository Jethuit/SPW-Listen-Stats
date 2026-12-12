@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

import com.jethuit.spw.listenstats.MainPlugin
import com.jethuit.spw.listenstats.PlaybackExtension
import com.jethuit.spw.listenstats.PluginSession
import com.jethuit.spw.listenstats.data.*
import com.jethuit.spw.listenstats.ui.StatsHostState
import com.jethuit.spw.listenstats.ui.StatsNavigationStateMachine.Event
import com.xuncorp.spw.workshop.api.Channel
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.awt.EventQueue
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private fun awaitRecording() {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (PluginSession.current == null) {
        check(System.nanoTime() < deadline) { "Recorder did not acquire storage" }
        Thread.sleep(10)
    }
}

private fun host() {
    fun <T> stub(type: Class<T>, call: (String) -> Any?): T = type.cast(
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ -> call(method.name) })
    val manager = stub(WorkshopApi.Manager::class.java) { if (it == "isPermissionGranted") false else null }
    val ui = stub(WorkshopApi.Ui::class.java) { null }
    WorkshopApi.instance = stub(WorkshopApi::class.java) {
        when (it) { "getManager" -> manager; "getUi" -> ui; else -> null }
    }
}

private fun plugin(root: Path) = MainPlugin(PluginContext("com.jethuit.spw.listenstats", "test",
    root.resolve("workshop/plugins/listenstats").toString(), "1.20.0", Channel.Steam))

private fun sample() = LiveSession("tail", "song", 100_000, 4_000, "Song", "", "", "",
    10_000, false, mutableListOf(ListeningSpan(100_000, 4_000)))

/** Run with a fresh plugin loader so earlier tests cannot accidentally warm up shutdown classes. */
private fun verifyHotReplacement(root: Path) {
    val parent = object : ClassLoader(MainPlugin::class.java.classLoader) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name.startsWith("com.jethuit.spw.listenstats.") || name.startsWith("LifecycleStorageRegressionTestKt") ||
                name.startsWith("org.sqlite.")) throw ClassNotFoundException(name)
            return super.loadClass(name, resolve)
        }
    }
    val urls = arrayOf(parent.javaClass, MainPlugin::class.java, org.sqlite.SQLiteConfig::class.java)
        .map { it.protectionDomain.codeSource.location }.toTypedArray()
    val db = URLClassLoader(urls, parent).use { loader ->
        val fixture = loader.loadClass("LifecycleStorageRegressionTestKt")
        fixture.getMethod("stopAfterUnload", Path::class.java, URLClassLoader::class.java)
            .invoke(null, root, loader) as Path
    }
    SqliteDriver.openReadOnly(db).use { connection ->
        connection.createStatement().use { sql ->
            sql.executeQuery("SELECT finalized, duration_ms FROM live_sessions WHERE id='tail'").use { rows ->
                check(rows.next() && rows.getInt(1) == 1 && rows.getLong(2) == 4000L)
            }
        }
    }
    println("PASS cold UI teardown and first live save after closing the plugin class loader")
}

fun stopAfterUnload(root: Path, loader: URLClassLoader): Path {
    check(MainPlugin::class.java.classLoader === loader)
    host()
    val active = plugin(root)
    active.start()
    awaitRecording()
    val session = checkNotNull(PluginSession.current)
    val db = LocalStatsDb.databasePath()
    val finished = PluginSession::class.java.getDeclaredField("storageFinished")
        .apply { isAccessible = true }.get(session) as CountDownLatch
    val lock = PlaybackTrackerSession::class.java.getDeclaredField("lock")
        .apply { isAccessible = true }.get(session.playback)
    try {
        runBlocking { withTimeout(10_000) { session.snapshotPreload.awaitInitialRead() } }
        EventQueue.invokeAndWait { StatsHostState.dispatch(Event.NavigatorChanged) }
        LiveStore.upsert(sample())
        // Force the old lifecycle worker to resume only after its classes are unavailable.
        synchronized(lock) {
            active.stop()
            loader.close()
        }
        EventQueue.invokeAndWait { StatsHostState.close() }
        check(finished.await(5, TimeUnit.SECONDS))
        val connection = LocalStatsDb::class.java.getDeclaredField("activeConnection").apply { isAccessible = true }
        check(connection.get(LocalStatsDb) == null)
        val log = Files.readString(db.parent.resolve("logs/status.log"))
        check("NoClassDefFoundError" !in log && "cleanup failed" !in log) { log.takeLast(2000) }
        return db
    } finally { active.stop() }
}

fun main(args: Array<String>) {
    val root = Path.of(args.first())
    if (args.size == 1) verifyHotReplacement(root.resolve("hot-replacement"))
    host()
    val active = plugin(root)
    active.start()
    awaitRecording()
    LiveStore.upsert(sample())
    val writing = CountDownLatch(1)
    val release = CountDownLatch(1)
    PerformanceProbe.counterSink = { stage ->
        if (stage == "DataFiles.sourceId" && Thread.currentThread().name == "ListenStats-Storage") {
            writing.countDown()
            release.await()
        }
    }
    if (args.getOrNull(1) == "exit") {
        active.stop()
        check(writing.await(5, TimeUnit.SECONDS))
        Files.createFile(root.resolve("exiting"))
        exitProcess(0)
    }
    val caller = Executors.newSingleThreadExecutor()
    try {
        caller.submit { active.stop() }.get(2, TimeUnit.SECONDS)
        check(writing.await(5, TimeUnit.SECONDS))
        val supersededRoot = root.resolve("superseded")
        val superseded = plugin(supersededRoot)
        caller.submit {
            superseded.start()
            superseded.stop()
            superseded.stop()
            active.start()
        }.get(2, TimeUnit.SECONDS)
        check(PluginSession.current == null && PluginSession.isStarting())
        PlaybackExtension().onPositionUpdated(900)
        release.countDown()
        awaitRecording()
        val restored = LiveStore.snapshot().single()
        check(restored == sample().copy(finalized = true))
        check(!Files.exists(supersededRoot))
        println("PASS stop and repeated enable return during a blocked final save; the next recorder reads its exact tail")
    } finally {
        release.countDown()
        PerformanceProbe.counterSink = null
        active.stop()
        caller.shutdownNow()
    }

    val childRoot = Files.createDirectories(root.resolve("shutdown"))
    val child = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
        "-Djava.awt.headless=true", "-Dorg.sqlite.tmpdir=" + System.getProperty("org.sqlite.tmpdir"),
        "-cp", System.getProperty("java.class.path"), "LifecycleStorageRegressionTestKt",
        childRoot.toString(), "exit").inheritIO().start()
    try {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!Files.exists(childRoot.resolve("exiting"))) {
            check(child.isAlive && System.nanoTime() < deadline)
            Thread.sleep(10)
        }
        val start = System.nanoTime()
        check(child.waitFor(6, TimeUnit.SECONDS) && child.exitValue() == 0)
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        check(elapsed >= 2500) { "Shutdown did not allow the final write its grace period: ${elapsed}ms" }
        println("PASS child JVM exited after ${elapsed}ms with its final write still blocked")
    } finally {
        if (child.isAlive) child.destroyForcibly()
    }
}
