package com.jethuit.spw.listenstats.ui

import net.bytebuddy.jar.asm.ClassReader
import net.bytebuddy.jar.asm.ClassVisitor
import net.bytebuddy.jar.asm.FieldVisitor
import net.bytebuddy.jar.asm.MethodVisitor
import net.bytebuddy.jar.asm.Opcodes
import net.bytebuddy.jar.asm.Type
import java.net.JarURLConnection
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/** Only reads class files. Discovery must never initialize the player or its services. */
data class HostMethod(val owner: String, val name: String, val descriptor: String) {
    val className: String get() = owner.replace('/', '.')
    val parameters: List<String> get() = Type.getArgumentTypes(descriptor).map { it.className }
    // Workshop compares parameter names with Class.getName(), which retains array descriptors.
    val jvmParameterNames: List<String> get() = Type.getArgumentTypes(descriptor).map {
        if (it.sort == Type.ARRAY) it.descriptor.replace('/', '.') else it.className
    }
    val returnType: String get() = Type.getReturnType(descriptor).descriptor
}

data class HostField(val owner: String, val name: String, val descriptor: String)
data class HostMethodBody(val method: HostMethod, val access: Int,
    val calls: List<HostMethod>, val fields: List<HostField>, val composeTrace: String? = null,
    val staticCalls: List<HostMethod> = emptyList(), val constructedTypes: List<String> = emptyList()) {
    val isStatic: Boolean get() = access and Opcodes.ACC_STATIC != 0
    val isPublic: Boolean get() = access and Opcodes.ACC_PUBLIC != 0
}

data class HostQueueClassShape(val parent: String?, val isEnum: Boolean, val instanceFields: List<HostField>)

class HostBytecodeIndex(val methods: List<HostMethodBody>, val fields: List<HostField>,
                        val queueClasses: Map<String, HostQueueClassShape> = emptyMap()) {
    private val bodies = methods.associateBy { it.method }
    fun body(method: HostMethod): HostMethodBody? = bodies[method]

    companion object {
        internal const val SUSPEND_LAMBDA = "kotlin/coroutines/jvm/internal/SuspendLambda"

        /** Class resources still identify the host when its loader omits CodeSource.location. */
        fun source(host: Class<*>): Path {
            val location = host.protectionDomain?.codeSource?.location
            if (location?.protocol == "file") return Path.of(location.toURI())

            val name = host.name.replace('.', '/') + ".class"
            val resource = host.getResource("/$name")
            if (resource?.protocol == "jar") {
                val connection = resource.openConnection() as JarURLConnection
                // Only inspect the URL; do not open a cached JarFile that can lock an update.
                connection.useCaches = false
                val archive = connection.jarFileURL
                if (archive.protocol == "file") return Path.of(archive.toURI())
            }
            if (resource?.protocol == "file") {
                var root = Path.of(resource.toURI())
                repeat(name.count { it == '/' } + 1) {
                    root = checkNotNull(root.parent) { "Host class resource has no classpath root: $resource" }
                }
                return root
            }
            error("Cannot locate host bytecode: ${host.name} " +
                "(source=${location?.protocol ?: "none"}, resource=${resource?.protocol ?: "none"})")
        }

        fun read(source: Path): HostBytecodeIndex {
            val methods = mutableListOf<HostMethodBody>()
            val fields = mutableListOf<HostField>()
            val queueClasses = mutableMapOf<String, HostQueueClassShape>()
            fun parse(bytes: ByteArray) {
                check(!Thread.currentThread().isInterrupted) { "Host discovery cancelled" }
                val pool = bytes.toString(Charsets.ISO_8859_1)
                val queueBody = pool.contains("com/xuncorp/pisces/PiscesMediaItem")
                val composeBody = pool.contains("androidx/compose/runtime/") ||
                    pool.contains("androidx/navigation3/runtime/NavBackStack") ||
                    pool.contains("androidx/navigation3/runtime/NavKey")
                if (!composeBody && !queueBody && !pool.contains("java/lang/Enum") && !pool.contains(SUSPEND_LAMBDA)) return
                val reader = ClassReader(bytes)
                if (!composeBody && !queueBody) {
                    val isEnum = reader.access and Opcodes.ACC_ENUM != 0
                    val parent = reader.superName
                    if (isEnum || parent == SUSPEND_LAMBDA) {
                        queueClasses[reader.className] = HostQueueClassShape(parent, isEnum, emptyList())
                    }
                    return
                }
                reader.accept(object : ClassVisitor(Opcodes.ASM9) {
                    private lateinit var owner: String
                    private var parent: String? = null
                    private var isEnum = false
                    private val instanceFields = if (queueBody) mutableListOf<HostField>() else null
                    override fun visit(version: Int, access: Int, name: String, signature: String?,
                        superName: String?, interfaces: Array<out String>?) {
                        owner = name
                        parent = superName
                        isEnum = access and Opcodes.ACC_ENUM != 0
                    }
                    override fun visitField(access: Int, name: String, descriptor: String,
                        signature: String?, value: Any?): FieldVisitor? {
                        val field = HostField(owner, name, descriptor)
                        fields += field
                        if (access and Opcodes.ACC_STATIC == 0) instanceFields?.add(field)
                        return null
                    }
                    override fun visitMethod(access: Int, name: String, descriptor: String,
                        signature: String?, exceptions: Array<out String>?): MethodVisitor {
                        val calls = mutableListOf<HostMethod>()
                        val reads = mutableListOf<HostField>()
                        val method = HostMethod(owner, name, descriptor)
                        val staticCalls = if (queueBody) mutableListOf<HostMethod>() else null
                        val constructed = if (queueBody) mutableListOf<String>() else null
                        return object : MethodVisitor(Opcodes.ASM9) {
                            private var lastConstant: String? = null
                            private var composeTrace: String? = null
                            override fun visitLdcInsn(value: Any) { lastConstant = value as? String }

                            override fun visitMethodInsn(opcode: Int, owner: String, name: String,
                                descriptor: String, isInterface: Boolean) {
                                if (owner == "androidx/compose/runtime/ComposerKt" && name == "traceEventStart")
                                    composeTrace = lastConstant
                                val called = HostMethod(owner, name, descriptor)
                                calls += called
                                if (opcode == Opcodes.INVOKESTATIC) staticCalls?.add(called)
                            }
                            override fun visitTypeInsn(opcode: Int, type: String) {
                                if (opcode == Opcodes.NEW) constructed?.add(type)
                            }
                            override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                                if (opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC)
                                    reads += HostField(owner, name, descriptor)
                            }
                            override fun visitEnd() {
                                methods += HostMethodBody(method, access, calls, reads, composeTrace,
                                    staticCalls.orEmpty(), constructed.orEmpty())
                            }
                        }
                    }
                    override fun visitEnd() {
                        if (queueBody || isEnum || parent == SUSPEND_LAMBDA) {
                            queueClasses[owner] = HostQueueClassShape(parent, isEnum, instanceFields.orEmpty())
                        }
                    }
                }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            }
            if (Files.isDirectory(source)) {
                Files.walk(source).use { paths ->
                    paths.filter { it.toString().endsWith(".class") }.forEach { parse(Files.readAllBytes(it)) }
                }
            } else JarFile(source.toFile()).use { jar ->
                for (entry in jar.entries()) {
                    check(!Thread.currentThread().isInterrupted) { "Host discovery cancelled" }
                    if (!entry.isDirectory && entry.name.endsWith(".class") && !entry.name.startsWith("META-INF/versions/"))
                        jar.getInputStream(entry).use { parse(it.readBytes()) }
                }
            }
            return HostBytecodeIndex(methods, fields, queueClasses)
        }
    }
}
