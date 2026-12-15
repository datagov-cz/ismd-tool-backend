package com.dia.ismdtoolbackend.utility.net;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicAddressesTest {

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254",
            "100.64.0.1", "0.0.0.0", "240.0.0.1", "224.0.0.1", "168.63.129.16",
            "::1", "fd00::1", "fe80::1", "::ffff:168.63.129.16", "64:ff9b::a83f:8110"})
    void nonPublic(String address) throws UnknownHostException {
        assertThat(PublicAddresses.isNonPublic(InetAddress.getByName(address))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"168.63.129.15", "168.63.129.17", "8.8.8.8", "100.128.0.1", "2001:4860:4860::8888"})
    void isPublic(String address) throws UnknownHostException {
        assertThat(PublicAddresses.isNonPublic(InetAddress.getByName(address))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {22, 8080, 32526})
    void portOutsideTheAllowedOnes_isRefusedBeforeTheLookup(int port) {
        var resolver = PublicAddresses.resolver(address -> false, Set.of(80, 443));

        assertThatThrownBy(() -> resolver.resolve("does-not-exist.invalid", port))
                .isInstanceOf(PublicAddresses.BlockedAddressException.class)
                .hasMessageContaining("port " + port);
    }

    @ParameterizedTest
    @ValueSource(ints = {80, 443})
    void allowedPort_resolves(int port) throws UnknownHostException {
        var resolver = PublicAddresses.resolver(address -> false, Set.of(80, 443));

        assertThat(resolver.resolve("127.0.0.1", port)).singleElement()
                .satisfies(endpoint -> assertThat(endpoint.getPort()).isEqualTo(port));
    }
}
