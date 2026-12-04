import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class PluginRegressionTest {
    @Test
    void phaseOneStorage(@TempDir Path scratch) {
        Phase1StorageRegressionTestKt.main(new String[] {scratch.toString()});
    }

    @Test
    void audioFingerprintStorageAndBridge(@TempDir Path scratch) {
        AudioFingerprintTestKt.main(new String[] {scratch.toString()});
    }

    @Test
    void hostDiscoveryAndCacheContracts() throws Exception {
        Files.createDirectories(Path.of("build/tests/host-discovery"));
        HostDiscoveryRegressionTestKt.main(new String[] {"build/tools/spw-host.jar"});
    }
}
