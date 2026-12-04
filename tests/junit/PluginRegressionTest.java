import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class PluginRegressionTest {
    @Test
    void phaseOneStorage(@TempDir Path scratch) {
        Phase1StorageRegressionTestKt.runPhaseOneStorage(scratch, false);
    }

    @Test
    void audioFingerprintStorage(@TempDir Path scratch) {
        AudioFingerprintTestKt.checkAudioFingerprint(scratch);
    }

    @Test
    void bridgeStartupAndIncrementalMerge(@TempDir Path scratch) {
        FingerprintBridgeRegressionTestKt.main(new String[] {scratch.toString()});
    }

    @Test
    void configurationUndo(@TempDir Path scratch) {
        UndoImportRegressionTestKt.main(new String[] {scratch.toString()});
    }

    @Test
    void hostDiscoveryAndCacheContracts() throws Exception {
        Files.createDirectories(Path.of("build/tests/host-discovery"));
        HostDiscoveryRegressionTestKt.main(new String[] {"build/tools/spw-host.jar"});
    }
}
