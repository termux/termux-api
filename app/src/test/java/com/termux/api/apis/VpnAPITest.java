package com.termux.api.apis;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

public class VpnAPITest {

    // VpnRequest.Cidr: address/prefix parsing
    @Test
    public void parsesIpv4WithPrefix() {
        VpnAPI.VpnRequest.Cidr cidr = VpnAPI.VpnRequest.Cidr.parse("172.19.0.1/30");
        assertEquals("172.19.0.1", cidr.address);
        assertEquals(30, cidr.prefixLength);
    }

    @Test
    public void parsesIpv6WithPrefix() {
        VpnAPI.VpnRequest.Cidr cidr = VpnAPI.VpnRequest.Cidr.parse("fdfe:dcba:9876::1/126");
        assertEquals("fdfe:dcba:9876::1", cidr.address);
        assertEquals(126, cidr.prefixLength);
    }

    @Test
    public void parsesDefaultRoutes() {
        assertEquals(0, VpnAPI.VpnRequest.Cidr.parse("0.0.0.0/0").prefixLength);
        assertEquals(0, VpnAPI.VpnRequest.Cidr.parse("::/0").prefixLength);
    }

    @Test
    public void bareAddressIsHostRoute() {
        assertEquals(32, VpnAPI.VpnRequest.Cidr.parse("10.0.0.1").prefixLength);
        assertEquals(128, VpnAPI.VpnRequest.Cidr.parse("2001:db8::1").prefixLength);
    }

    @Test
    public void rejectsPrefixAboveFamilyMaximum() {
        assertThrows(IllegalArgumentException.class, () -> VpnAPI.VpnRequest.Cidr.parse("10.0.0.0/33"));
        assertThrows(IllegalArgumentException.class, () -> VpnAPI.VpnRequest.Cidr.parse("2001:db8::/129"));
    }

    @Test
    public void rejectsNegativeOrMalformedPrefix() {
        assertThrows(IllegalArgumentException.class, () -> VpnAPI.VpnRequest.Cidr.parse("10.0.0.0/-1"));
        assertThrows(IllegalArgumentException.class, () -> VpnAPI.VpnRequest.Cidr.parse("10.0.0.0/"));
        assertThrows(IllegalArgumentException.class, () -> VpnAPI.VpnRequest.Cidr.parse("10.0.0.0/x"));
    }

    // VpnRequest: MTU and IPv6
    private static final List<String> IPV4_ONLY = Collections.singletonList("172.19.0.1/30");
    private static final List<String> IPV4_ROUTE = Collections.singletonList("0.0.0.0/0");

    @Test
    public void allowsSmallMtuWithIpv4Only() {
        VpnAPI.VpnRequest.checkIpv6Mtu(576, IPV4_ONLY, IPV4_ROUTE);
    }

    @Test
    public void allowsIpv6AtTheMinimumMtu() {
        VpnAPI.VpnRequest.checkIpv6Mtu(VpnAPI.VpnRequest.MIN_IPV6_MTU, VpnAPI.VpnRequest.DEFAULT_ADDRESSES,
            VpnAPI.VpnRequest.DEFAULT_ROUTES);
    }

    @Test
    public void rejectsIpv6AddressBelowTheMinimumMtu() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
            VpnAPI.VpnRequest.checkIpv6Mtu(1279, VpnAPI.VpnRequest.DEFAULT_ADDRESSES, IPV4_ROUTE));
        assertTrue(e.getMessage().contains("1280"));
    }

    @Test
    public void rejectsIpv6RouteBelowTheMinimumMtu() {
        assertThrows(IllegalArgumentException.class, () ->
            VpnAPI.VpnRequest.checkIpv6Mtu(576, IPV4_ONLY, Arrays.asList("0.0.0.0/0", "::/0")));
    }

    // VpnRequest: list extras
    private static final List<String> FALLBACK = Collections.singletonList("default");

    @Test
    public void absentListGivesFallback() {
        assertEquals(FALLBACK, VpnAPI.VpnRequest.parseList("routes", false, null, FALLBACK));
    }

    @Test
    public void valuesAreTrimmed() {
        assertEquals(Arrays.asList("com.example.a", "com.example.b"),
            VpnAPI.VpnRequest.parseList("allow", true, new String[]{" com.example.a", "com.example.b "}, FALLBACK));
    }

    @Test
    public void rejectsBlankValue() {
        // An allow list of only blanks must not become "no allow list", which is every app.
        assertThrows(IllegalArgumentException.class,
            () -> VpnAPI.VpnRequest.parseList("allow", true, new String[]{" "}, Collections.emptyList()));
        assertThrows(IllegalArgumentException.class,
            () -> VpnAPI.VpnRequest.parseList("allow", true, new String[]{"com.example.a", ""}, Collections.emptyList()));
    }

    @Test
    public void rejectsPresentListOfWrongType() {
        // Present but neither a string nor a string array: not the same as absent, which for an
        // allow list would mean every app.
        assertThrows(IllegalArgumentException.class,
            () -> VpnAPI.VpnRequest.parseList("allow", true, null, Collections.emptyList()));
    }

    @Test
    public void rejectsEmptyList() {
        assertThrows(IllegalArgumentException.class,
            () -> VpnAPI.VpnRequest.parseList("routes", true, new String[0], FALLBACK));
    }

    // VpnOwnership: overlapping starts and revocation
    @Test
    public void handoverMakesOwnerAndNextEstablishDisplacesIt() {
        VpnAPI.VpnOwnership<String> ownership = new VpnAPI.VpnOwnership<>();
        VpnAPI.VpnOwnership.Established<String> a = ownership.established(ownership.revocations());
        assertNull(a.displaced);
        assertTrue(ownership.handedOver(a.generation, "A"));

        VpnAPI.VpnOwnership.Established<String> b = ownership.established(ownership.revocations());
        assertEquals("A", b.displaced);
        assertTrue(ownership.handedOver(b.generation, "B"));
    }

    @Test
    public void lateHandoverOfReplacedInterfaceDoesNotTakeOver() {
        // A and B establish in turn; B's descriptor reaches its client first, A's last.
        VpnAPI.VpnOwnership<String> ownership = new VpnAPI.VpnOwnership<>();
        VpnAPI.VpnOwnership.Established<String> a = ownership.established(ownership.revocations());
        VpnAPI.VpnOwnership.Established<String> b = ownership.established(ownership.revocations());
        assertNull(b.displaced);
        assertTrue(ownership.handedOver(b.generation, "B"));
        assertFalse(ownership.handedOver(a.generation, "A"));

        // B still owns it: a revoke stops B, not A.
        assertEquals("B", ownership.revoked());
    }

    @Test
    public void revokeDuringHandoverStopsThatCommand() {
        VpnAPI.VpnOwnership<String> ownership = new VpnAPI.VpnOwnership<>();
        VpnAPI.VpnOwnership.Established<String> a = ownership.established(ownership.revocations());
        assertNull(ownership.revoked());
        assertFalse(ownership.handedOver(a.generation, "A"));
    }

    @Test
    public void revokeClearsOwnerOnce() {
        VpnAPI.VpnOwnership<String> ownership = new VpnAPI.VpnOwnership<>();
        VpnAPI.VpnOwnership.Established<String> a = ownership.established(ownership.revocations());
        assertTrue(ownership.handedOver(a.generation, "A"));
        assertEquals("A", ownership.revoked());
        assertNull(ownership.revoked());

        VpnAPI.VpnOwnership.Established<String> b = ownership.established(ownership.revocations());
        assertNull(b.displaced);
        assertTrue(ownership.handedOver(b.generation, "B"));
    }

    @Test
    public void revocationDuringEstablishIsNotPublished() {
        // onRevoke() runs on another thread: between establish() and the record of its result.
        VpnAPI.VpnOwnership<String> ownership = new VpnAPI.VpnOwnership<>();
        VpnAPI.VpnOwnership.Established<String> a = ownership.established(ownership.revocations());
        assertTrue(ownership.handedOver(a.generation, "A"));
        long before = ownership.revocations();
        assertEquals("A", ownership.revoked());
        assertNull(ownership.established(before));
        // Nothing was published: a later start begins afresh.
        VpnAPI.VpnOwnership.Established<String> b = ownership.established(ownership.revocations());
        assertNull(b.displaced);
        assertTrue(ownership.handedOver(b.generation, "B"));
    }

    // StartRequests: the service stops only after its last request

    @Test
    public void earlierRequestFinishingDoesNotStopTheService() {
        // A waits for consent; B arrives and fails at once: the service must keep running for A.
        VpnAPI.StartRequests requests = new VpnAPI.StartRequests();
        requests.started(1);
        requests.started(2);
        assertEquals(VpnAPI.StartRequests.KEEP_RUNNING, requests.finished());
        assertEquals(2, requests.finished());
    }

    @Test
    public void lastRequestStopsWithTheLatestStartId() {
        VpnAPI.StartRequests requests = new VpnAPI.StartRequests();
        requests.started(1);
        assertEquals(1, requests.finished());
        requests.started(2);
        requests.started(3);
        assertEquals(VpnAPI.StartRequests.KEEP_RUNNING, requests.finished());
        assertEquals(3, requests.finished());
    }

}
