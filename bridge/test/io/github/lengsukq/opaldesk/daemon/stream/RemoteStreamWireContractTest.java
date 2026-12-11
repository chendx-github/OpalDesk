package io.github.lengsukq.opaldesk.daemon.stream;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Pins the remote-stream wire contract this fork deliberately does NOT change.
 *
 * <p>This build forks its applicationId to {@code com.chendx.opaldesk} so it installs beside the
 * upstream {@code io.github.lengsukq.opaldesk} app, and forks every identifier that only the two
 * daemons share (ctl socket, NEED_BINDER action, Binder descriptor, provider authority, daemon
 * directory). The two values below are different: they are the public protocol the macOS companion
 * connects to ({@code macos/OpalDeskMac/Sources/OpalDeskCore/Protocol/OpalCastConstants.swift}
 * sets {@code abstractSocketName = "opaldesk_stream"} and the default port to 19878). Renaming
 * them on the daemon side alone would break USB/LAN companion streaming for every existing
 * companion app, so a "coexistence" rename here must change both sides in the same commit.
 *
 * <p>Accepted trade-off (documented, not a bug): while the upstream daemon and this build's daemon
 * run at the same time, the upstream daemon owns {@code @opaldesk_stream} and this build's USB
 * companion stream fails soft with an explanatory hint; LAN clients contend for 19878 only if both
 * daemons serve them at once. Local desktop, virtual displays, input and activation are unaffected.
 */
public class RemoteStreamWireContractTest {

    @Test
    public void usbAbstractSocketNameStaysTheCompanionContract() {
        assertEquals(
                "Companion wire contract: rename only together with OpalCastConstants.swift",
                "opaldesk_stream",
                RemoteStreamServer.USB_SOCKET_NAME);
    }

    @Test
    public void defaultWifiPortStaysTheCompanionContract() {
        assertEquals(
                "Companion wire contract: rename only together with OpalCastConstants.swift",
                19878,
                RemoteStreamServer.DEFAULT_WIFI_PORT);
    }

    @Test
    public void usbStreamBindFailureExplainsTheLikelyUpstreamCollision() {
        // Fail-soft must stay explainable: a silent degrade looks like a broken companion.
        String hint = RemoteTlsAcceptor.USB_STREAM_BIND_FAILED_HINT;
        org.junit.Assert.assertTrue("hint must name the contended socket", hint.contains(RemoteStreamServer.USB_SOCKET_NAME));
        org.junit.Assert.assertTrue("hint must say what is unavailable", hint.contains("USB companion stream unavailable"));
        org.junit.Assert.assertTrue("hint must say how to recover", hint.contains("until it stops"));
    }
}
