package com.sharp.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharp.service.ProxyQualityService.CheckRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProxyQualityServiceTest {

    private final ProxyQualityService service = new ProxyQualityService(new ObjectMapper());

    @AfterEach
    void stop() {
        service.stop();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.1", "0127.0.0.1", "0x7f000001", "10.0.0.1", "100.64.0.1",
            "169.254.169.254", "168.63.129.16", "172.16.0.1", "192.168.0.1", "198.18.0.1", "224.0.0.1",
            "[::1]", "::ffff:127.0.0.1", "fc00::1", "fe80::1", "2001:db8::1", "2002:7f00:0001::1"})
    void rejectsNonPublicProxyAddresses(String host) {
        assertThrows(IllegalArgumentException.class,
                () -> service.check(new CheckRequest(host, 3128, "http", null, null), "test"));
    }

    @Test
    void rejectsNonPublicLookupAddresses() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.check(new CheckRequest("192.0.2.1", null, null, null, null), "test"));
        assertTrue(error.getMessage().contains("公网 IPv4 或 IPv6"));
    }

    @Test
    void acceptsPublicIpv4AndIpv6Literals() {
        assertTrue(PublicIpAddress.isPublic(PublicIpAddress.parseLiteral("8.8.8.8")));
        assertTrue(PublicIpAddress.isPublic(PublicIpAddress.parseLiteral("2606:4700:4700::1111")));
    }

    @Test
    void rejectsCredentialControlCharactersWithoutEchoingCredentials() {
        String secret = "line1\nline2";
        CheckRequest request = new CheckRequest("8.8.8.8", 3128, "http", "username", secret);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.check(request, "test"));
        assertTrue(error.getMessage().contains("控制字符"));
        assertFalse(error.getMessage().contains("line1"));
        assertFalse(request.toString().contains("line1"));
    }
}
