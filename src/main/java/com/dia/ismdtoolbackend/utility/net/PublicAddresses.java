package com.dia.ismdtoolbackend.utility.net;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Keeps requests to URLs from outside data (catalogue download links) off the server's own network. Same rule as
 * the validator's {@code UtilityMethods.isNonPublicAddress}.
 */
public final class PublicAddresses {

    private static final byte[] IPV4_COMPATIBLE_PREFIX = new byte[12];
    private static final byte[] NAT64_PREFIX = {0, 0x64, (byte) 0xFF, (byte) 0x9B, 0, 0, 0, 0, 0, 0, 0, 0};
    /** Azure's platform endpoint (WireServer): in a public range, reachable from every Azure host. */
    private static final byte[] AZURE_PLATFORM = {(byte) 168, 63, (byte) 129, 16};

    private PublicAddresses() {
    }

    /**
     * Loopback, private, link-local (cloud metadata), CGNAT, multicast, reserved, their IPv6 forms, and Azure's
     * platform endpoint.
     */
    public static boolean isNonPublic(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = b[0] & 0xFF;
            int second = b[1] & 0xFF;
            return first == 0 || first >= 240 || (first == 100 && second >= 64 && second <= 127)
                    || Arrays.equals(b, AZURE_PLATFORM);
        }
        if (address instanceof Inet6Address) {
            return (b[0] & 0xFE) == 0xFC || hasPrefix(b, IPV4_COMPATIBLE_PREFIX) || hasPrefix(b, NAT64_PREFIX);
        }
        return false;
    }

    private static boolean hasPrefix(byte[] address, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if (address[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Resolves each host once and refuses it when any of its addresses is blocked; the connection goes to the
     * addresses checked here, so a second lookup (DNS rebinding) cannot swap in another one. A port outside
     * {@code allowedPorts} is refused before the lookup, so no connection is opened to it.
     */
    public static DnsResolver resolver(Predicate<InetAddress> blocked, Set<Integer> allowedPorts) {
        return new GuardedResolver(blocked, allowedPorts);
    }

    private record GuardedResolver(Predicate<InetAddress> blocked, Set<Integer> allowedPorts) implements DnsResolver {

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            InetAddress[] addresses = SystemDefaultDnsResolver.INSTANCE.resolve(host);
            for (InetAddress address : addresses) {
                if (blocked.test(address)) {
                    throw new BlockedAddressException(host, address);
                }
            }
            return addresses;
        }

        @Override
        public List<InetSocketAddress> resolve(String host, int port) throws UnknownHostException {
            if (!allowedPorts.contains(port)) {
                throw new BlockedAddressException(host, port);
            }
            List<InetSocketAddress> endpoints = new ArrayList<>();
            for (InetAddress address : resolve(host)) {
                endpoints.add(new InetSocketAddress(address, port));
            }
            return endpoints;
        }

        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            return resolve(host)[0].getCanonicalHostName();
        }
    }

    /** A host that resolves to an address the resolver refuses, or a port it refuses. */
    public static final class BlockedAddressException extends UnknownHostException {
        BlockedAddressException(String host, InetAddress address) {
            super("host " + host + " resolves to non-public address " + address.getHostAddress());
        }

        BlockedAddressException(String host, int port) {
            super("port " + port + " of " + host + " is not allowed");
        }
    }
}
