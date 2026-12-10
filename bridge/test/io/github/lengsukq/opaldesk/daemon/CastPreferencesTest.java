package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.audio.AudioStreamCapturer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import static org.junit.Assert.*;

public class CastPreferencesTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void defaultsAndNormalization() {
        assertEquals(128_000, AudioStreamCapturer.normalizeBitrate(128_000));
        assertEquals(256_000, AudioStreamCapturer.normalizeBitrate(0));
        assertEquals(256_000, AudioStreamCapturer.normalizeBitrate(500_000));
        assertEquals(320_000, AudioStreamCapturer.normalizeBitrate(320_000));
    }

    @Test public void newPreferencesPersistAndLegacyConfigRetainsDefaults() throws Exception {
        File main = temp.newFile("main.conf");
        File profiles = temp.newFile("profiles.conf");
        DaemonConfig config = new DaemonConfig(main, profiles);
        assertEquals(256_000, config.getCastAudioBitrate());
        assertFalse(config.isPseudoBlackoutPreferred());
        config.saveMainConf();
        String[] fields = new String(Files.readAllBytes(main.toPath()), StandardCharsets.UTF_8).trim().split(",");
        // 20 fields since the default resolution of new windows was appended (was 18). Older files with
        // fewer fields must keep loading with their defaults, which the legacy part below verifies.
        assertEquals(20, fields.length);
        Files.write(main.toPath(), String.join(",", java.util.Arrays.copyOf(fields, 16)).getBytes(StandardCharsets.UTF_8));
        DaemonConfig legacy = new DaemonConfig(main, profiles);
        legacy.loadAll();
        assertEquals(256_000, legacy.getCastAudioBitrate());
        assertFalse(legacy.isPseudoBlackoutPreferred());
        legacy.setCastAudioBitrate(320_000);
        legacy.setPseudoBlackoutPreferred(true);
        DaemonConfig restored = new DaemonConfig(main, profiles);
        restored.loadAll();
        assertEquals(320_000, restored.getCastAudioBitrate());
        assertTrue(restored.isPseudoBlackoutPreferred());
    }
}
