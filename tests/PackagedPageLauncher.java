import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.pf4j.DefaultPluginDescriptor;
import org.pf4j.DefaultPluginManager;
import org.pf4j.PluginClassLoader;

/** Load package classes in the same plugin-first order as Workshop, with isolated test state. */
public final class PackagedPageLauncher {
    public static void main(String[] args) throws Exception {
        Path unpacked = Path.of(args[0]);
        Path fixtures = Path.of(args[1]);
        String hostVersion = args[2];
        boolean expectIncompatible = Boolean.parseBoolean(args[3]);
        String hostArchive = args[4];
        ClassLoader host = PackagedPageLauncher.class.getClassLoader();
        var descriptor = new DefaultPluginDescriptor("com.jethuit.spw.listenstats", "Test", "", "1.0.0", "", "*", "");
        var manager = new DefaultPluginManager(unpacked.resolve("isolated-plugin-root"));
        try (var plugin = new PluginClassLoader(manager, descriptor, host)) {
            plugin.addFile(unpacked.resolve("classes").toFile());
            plugin.addFile(fixtures.toFile());
            try (var paths = Files.list(unpacked.resolve("lib"))) {
                paths.filter(path -> path.toString().endsWith(".jar")).sorted()
                    .forEach(path -> plugin.addFile(path.toFile()));
            }
            Class<?> guard = plugin.loadClass("com.jethuit.spw.listenstats.ui.HostUiCompatibility");
            try {
                Object compatibility = guard.getMethod("check", String.class, ClassLoader.class, ClassLoader.class)
                    .invoke(guard.getField("INSTANCE").get(null), hostVersion, plugin, host);
                if (expectIncompatible) throw new AssertionError("Expected an incompatible package");
                System.out.println("PASS " + compatibility);
            } catch (InvocationTargetException error) {
                if (!expectIncompatible || !error.getCause().getClass().getSimpleName().equals("IncompatibleStatisticsUi"))
                    throw error;
                System.out.println("PASS incompatible package stops before UI registration: " + error.getCause().getMessage());
                return;
            }
            plugin.loadClass("PackagedPageRegressionTestKt").getMethod("main", String[].class)
                .invoke(null, (Object) new String[] {hostArchive, hostVersion, unpacked.toString()});
        }
    }
}
