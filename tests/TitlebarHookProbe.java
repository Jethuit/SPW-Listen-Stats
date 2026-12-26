import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;
import com.jethuit.spw.listenstats.ui.*;

/** Read-only host compatibility check. Does not start SPW or install a hook. */
public final class TitlebarHookProbe {
    public static void main(String[] args) throws Exception {
        var index = HostBytecodeIndex.Companion.read(Path.of(args[1]));
        var targets = HostUiDiscovery.INSTANCE.discover(index);
        if (!targets.getWarnings().isEmpty() || targets.getCaption() == null || targets.getTheme() == null)
            throw new AssertionError("Incomplete discovery: " + targets.getWarnings());
        var bridge = new HostUiBridge(targets, TitlebarHookProbe.class.getClassLoader(),
            () -> HostAppearanceReader.INSTANCE.read());
        if (bridge.getCaption() == null || bridge.getSidebarSelection() == null || !bridge.getWarnings().isEmpty())
            throw new AssertionError("UI reflection failed: " + bridge.getWarnings());
        // Exercise the exact resolver used by WorkshopHookRegistrar. No transformations.
        Class<?> resolver = Class.forName("com.xuncorp.voxzen.workshop.hooks.\u052a");
        Object instance = Arrays.stream(resolver.getDeclaredFields())
            .filter(f -> Modifier.isStatic(f.getModifiers()) && f.getType() == resolver)
            .findFirst().orElseThrow().get(null);
        Method resolve = Arrays.stream(resolver.getDeclaredMethods())
            .filter(m -> Modifier.isPublic(m.getModifiers()) && Arrays.equals(m.getParameterTypes(),
                new Class<?>[] {String.class, String.class, String.class, List.class}))
            .findFirst().orElseThrow();
        var sites = new ArrayList<>(List.of(targets.getCaption().getEntry(), targets.getLayer(), targets.getPage(),
                targets.getSidebar().getEntry(), targets.getSidebar().getStyle()));
        if (targets.getEntryContent() != null) sites.add(targets.getEntryContent());
        else if (args[0].equals("1.21.0")) throw new AssertionError("Missing SPW entry decorator");
        for (var site : sites) {
            var signature = site.getTarget().getJvmParameterNames();
            var parameters = signature.subList(0, signature.size() - (site == targets.getLayer() ? 3 : 2));
            try {
                if (resolve.invoke(instance, site.getTarget().getClassName(), site.getTarget().getName(),
                        site.getCallerClass(), parameters) == null) throw new AssertionError("Missing hook site");
            } catch (InvocationTargetException failure) {
                throw new AssertionError("Host resolver rejected " + site, failure.getCause());
            }
        }
        System.out.println("PASS SPW " + args[0] + ": fresh discovery, debug caption, containing Layer and navigation resolve");
        System.out.println("PASS navigator/back overlay, three desktop transforms and reactive theme signatures");
        System.out.println("PASS native sidebar route accessor resolves at one lazy-item call site");
        System.out.println("PASS sidebar-only style provider resolves without a default-parameter mask");
        if (targets.getEntryContent() != null)
            System.out.println("PASS native entry content resolves only inside SPW's state holder");
        System.out.println("LIMIT: no live hook installation, AOT, DWM or real plugin coexistence exercised");
    }
}
