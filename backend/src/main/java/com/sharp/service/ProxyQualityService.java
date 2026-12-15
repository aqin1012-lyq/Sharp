package com.sharp.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.IDN;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
public class ProxyQualityService {

    private static final String ECHO_URL = "https://icanhazip.com/";
    private static final String PROFILE_URL = "https://api.ipquery.io/";
    private static final String PROFILE_SOURCE = "IPQuery";
    private static final Set<String> PROTOCOLS = Set.of("http", "https", "socks4", "socks4a", "socks5", "socks5h");
    private static final int CONCURRENT_LIMIT = 4;
    private static final int CURL_TIMEOUT_SECONDS = 7;
    private static final int MAX_RESPONSE_BYTES = 16_384;

    private final ObjectMapper mapper;
    private final Semaphore activeChecks = new Semaphore(CONCURRENT_LIMIT);
    private final Map<String, Integer> checksByUser = new HashMap<>();
    private long windowStart = System.nanoTime();
    private int checksThisMinute;
    private final ThreadPoolExecutor dns = new ThreadPoolExecutor(0, CONCURRENT_LIMIT, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> daemonThread(task, "proxy-quality-dns"));

    public ProxyQualityService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public CheckResult check(CheckRequest request, String user) {
        if (user == null) throw new IllegalArgumentException("请先登录");
        if (request.host() == null || request.host().isBlank() || request.host().length() > 254) {
            throw new IllegalArgumentException("请输入有效的公网 IP 或代理域名");
        }
        if (!activeChecks.tryAcquire()) throw new IllegalArgumentException("检测较繁忙，请稍后重试");
        try {
            takeRateLimit(user);
            String host = request.host().strip();
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            if (request.port() == null) {
                return lookupProfile(requirePublicLiteral(host), null);
            }
            return testProxy(request, host);
        } finally {
            activeChecks.release();
        }
    }

    private synchronized void takeRateLimit(String user) {
        long now = System.nanoTime();
        if (now - windowStart >= TimeUnit.MINUTES.toNanos(1)) {
            windowStart = now;
            checksThisMinute = 0;
            checksByUser.clear();
        }
        if (checksThisMinute >= 48 || checksByUser.getOrDefault(user, 0) >= 12) {
            throw new IllegalArgumentException("检测过于频繁，请稍后重试");
        }
        checksThisMinute++;
        checksByUser.merge(user, 1, Integer::sum);
    }

    private CheckResult testProxy(CheckRequest request, String host) {
        if (request.port() < 1 || request.port() > 65535) throw new IllegalArgumentException("端口必须在 1 到 65535 之间");
        String protocol = request.protocol() == null ? "" : request.protocol().toLowerCase(Locale.ROOT).strip();
        if (!PROTOCOLS.contains(protocol)) throw new IllegalArgumentException("请选择支持的代理协议");
        String username = credential(request.username());
        String password = credential(request.password());
        if (username.contains(":") || (username.isEmpty() && !password.isEmpty())) {
            throw new IllegalArgumentException("代理用户名不能为空或包含冒号");
        }
        if (protocol.startsWith("socks4") && !password.isEmpty()) {
            throw new IllegalArgumentException("SOCKS4 和 SOCKS4a 只支持用户名，请清空密码或选择 SOCKS5");
        }

        List<String> arguments = proxyArguments(protocol, host, request.port());
        String config = username.isEmpty() ? "" : "proxy-user = \"" + escapeConfig(username + ":" + password) + "\"\n";
        long start = System.nanoTime();
        CurlResponse response = runCurl(ECHO_URL, arguments, config);
        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        if (response.connectStatus() == 407 || response.exitCode() == 97) {
            throw new IllegalArgumentException("代理握手失败，请检查协议和认证信息");
        }
        if (response.exitCode() == 28) throw new IllegalArgumentException("代理连接超时");
        if (response.exitCode() == 7) throw new IllegalArgumentException("无法连接代理，请检查地址和端口");
        if (response.exitCode() == 35 || response.exitCode() == 60) {
            throw new IllegalArgumentException("TLS 连接或证书验证失败，请检查代理协议和证书");
        }
        if (!response.successful()) throw new IllegalArgumentException("代理未能连接出口检测服务");

        InetAddress exit = PublicIpAddress.parseLiteral(response.body().strip());
        if (exit == null || !PublicIpAddress.isPublic(exit)) throw new IllegalArgumentException("检测服务未返回有效的公网出口 IP");
        return lookupProfile(exit, latencyMs);
    }

    private List<String> proxyArguments(String protocol, String host, int port) {
        InetAddress address = PublicIpAddress.parseLiteral(host);
        if (address != null) {
            validateProxyAddress(address);
            return List.of("--proxy", protocol + "://" + uriHost(address) + ":" + port);
        }

        String hostname = normalizeHostname(host);
        address = resolveProxyHost(hostname);
        if (!protocol.equals("https")) {
            return List.of("--proxy", protocol + "://" + uriHost(address) + ":" + port);
        }
        // Pin the connection to a vetted address while preserving the hostname for HTTPS certificate checks.
        return List.of("--proxy", protocol + "://" + hostname + ":" + port,
                "--resolve", hostname + ":" + port + ":" + uriHost(address));
    }

    private InetAddress resolveProxyHost(String hostname) {
        Future<InetAddress[]> resolution;
        try {
            resolution = dns.submit(() -> InetAddress.getAllByName(hostname + "."));
        } catch (RejectedExecutionException e) {
            throw new IllegalArgumentException("代理域名解析较繁忙，请稍后重试");
        }
        try {
            InetAddress[] addresses = resolution.get(2, TimeUnit.SECONDS);
            for (InetAddress address : addresses) validateProxyAddress(address);
            for (InetAddress address : addresses) {
                if (address instanceof Inet4Address) return address;
            }
            return addresses[0];
        } catch (TimeoutException e) {
            throw new IllegalArgumentException("代理域名解析超时");
        } catch (ExecutionException e) {
            throw new IllegalArgumentException("无法解析代理域名");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("代理检测已中断");
        } finally {
            resolution.cancel(true);
        }
    }

    private static void validateProxyAddress(InetAddress address) {
        if (!PublicIpAddress.isPublic(address)) throw new IllegalArgumentException("仅支持公网代理地址");
        try {
            if (NetworkInterface.getByInetAddress(address) != null) {
                throw new IllegalArgumentException("不能检测当前服务器的地址");
            }
        } catch (SocketException e) {
            throw new IllegalArgumentException("无法验证代理地址");
        }
    }

    private static InetAddress requirePublicLiteral(String host) {
        InetAddress address = PublicIpAddress.parseLiteral(host);
        if (address == null || !PublicIpAddress.isPublic(address)) {
            throw new IllegalArgumentException("请输入有效的公网 IPv4 或 IPv6 地址");
        }
        return address;
    }

    private static String normalizeHostname(String host) {
        String hostname;
        try {
            hostname = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("代理地址格式不正确");
        }
        if (hostname.endsWith(".")) hostname = hostname.substring(0, hostname.length() - 1);
        int lastDot = hostname.lastIndexOf('.');
        if (lastDot < 1 || hostname.length() > 253 || !hostname.substring(lastDot + 1).matches("[a-z][a-z0-9-]*")) {
            throw new IllegalArgumentException("请输入有效的公网 IP 或代理域名");
        }
        return hostname;
    }

    private static String credential(String value) {
        if (value == null) return "";
        if (value.getBytes(StandardCharsets.UTF_8).length > 255 || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("代理认证信息过长或包含控制字符");
        }
        return value;
    }

    private static String escapeConfig(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String uriHost(InetAddress address) {
        String host = address.getHostAddress();
        return address instanceof Inet4Address ? host : "[" + host + "]";
    }

    private CheckResult lookupProfile(InetAddress ip, Long latencyMs) {
        String address = ip.getHostAddress();
        Instant checkedAt = Instant.now();
        try {
            CurlResponse response = runCurl(PROFILE_URL + address, List.of(), "");
            if (response.successful()) {
                JsonNode profile = mapper.readTree(response.body());
                if (profile != null && ip.equals(PublicIpAddress.parseLiteral(profile.path("ip").asText()))) {
                    JsonNode location = profile.path("location");
                    JsonNode isp = profile.path("isp");
                    JsonNode risk = profile.path("risk");
                    Boolean mobile = flag(risk, "is_mobile");
                    Boolean datacenter = flag(risk, "is_datacenter");
                    JsonNode score = risk.path("risk_score");
                    Integer riskScore = score.isIntegralNumber() && score.canConvertToInt() ? score.intValue() : null;
                    String networkType = Boolean.TRUE.equals(mobile) ? "mobile"
                            : Boolean.TRUE.equals(datacenter) ? "datacenter" : null;
                    return new CheckResult(address, latencyMs, text(location, "country"), text(location, "state"),
                            text(location, "city"), text(isp, "asn"), text(isp, "org"), networkType,
                            flag(risk, "is_proxy"), flag(risk, "is_vpn"), flag(risk, "is_tor"), datacenter,
                            null, mobile, riskScore, PROFILE_SOURCE, null, checkedAt);
                }
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // A profile lookup failure must not discard the address measured by the proxy test.
        }
        return new CheckResult(address, latencyMs, null, null, null, null, null, null,
                null, null, null, null, null, null, null, PROFILE_SOURCE, "IP 资料查询失败，请稍后重试", checkedAt);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.textValue().isBlank() ? value.textValue() : null;
    }

    private static Boolean flag(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isBoolean() ? value.booleanValue() : null;
    }

    private static CurlResponse runCurl(String url, List<String> options, String config) {
        List<String> command = new ArrayList<>(List.of("/usr/bin/curl", "-q", "--silent", "--noproxy", "",
                "--proto", "=https", "--connect-timeout", "4", "--max-time", Integer.toString(CURL_TIMEOUT_SECONDS),
                "--max-filesize", Integer.toString(MAX_RESPONSE_BYTES), "--write-out", "\n%{http_code}\n%{http_connect}",
                "--config", "-"));
        command.addAll(options);
        command.add(url);
        ProcessBuilder builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        // Disallow environment proxy overrides and TLS configuration overrides.
        builder.environment().clear();
        Process process = null;
        try {
            Process started = builder.start();
            process = started;
            FutureTask<byte[]> output = new FutureTask<>(() -> started.getInputStream().readNBytes(MAX_RESPONSE_BYTES + 9));
            daemonThread(output, "proxy-quality-response").start();
            try (var input = started.getOutputStream()) {
                input.write(config.getBytes(StandardCharsets.UTF_8));
            }
            if (!started.waitFor(CURL_TIMEOUT_SECONDS + 1, TimeUnit.SECONDS)) {
                throw new IllegalArgumentException("网络检测超时");
            }
            byte[] reply = output.get(1, TimeUnit.SECONDS);
            return parseCurlResponse(started.exitValue(), reply);
        } catch (IOException | ExecutionException e) {
            throw new IllegalArgumentException("网络检测服务不可用，请稍后重试");
        } catch (TimeoutException e) {
            throw new IllegalArgumentException("网络检测超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("网络检测已中断");
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    private static CurlResponse parseCurlResponse(int exitCode, byte[] reply) {
        int bodyBytes = reply.length - 8;
        if (bodyBytes < 0 || bodyBytes > MAX_RESPONSE_BYTES) return new CurlResponse(exitCode, 0, 0, "");
        String status = new String(reply, bodyBytes, 8, StandardCharsets.US_ASCII);
        if (!status.matches("\n[0-9]{3}\n[0-9]{3}")) return new CurlResponse(exitCode, 0, 0, "");
        return new CurlResponse(exitCode, Integer.parseInt(status.substring(1, 4)),
                Integer.parseInt(status.substring(5)), new String(reply, 0, bodyBytes, StandardCharsets.UTF_8));
    }

    private static Thread daemonThread(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    @PreDestroy
    void stop() {
        dns.shutdownNow();
    }

    public record CheckRequest(String host, Integer port, String protocol,
                               @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String username,
                               @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password) {
        @Override
        public String toString() {
            return "CheckRequest";
        }
    }

    public record CheckResult(String ip, Long latencyMs, String country, String region, String city, String asn,
                              String organization, String networkType, Boolean proxy, Boolean vpn, Boolean tor,
                              Boolean datacenter, Boolean abusive, Boolean mobile, Integer riskScore, String source, String profileError,
                              Instant checkedAt) {
    }

    private record CurlResponse(int exitCode, int status, int connectStatus, String body) {
        boolean successful() {
            return exitCode == 0 && status == 200;
        }
    }
}
