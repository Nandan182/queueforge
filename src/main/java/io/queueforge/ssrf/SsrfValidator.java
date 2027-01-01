package io.queueforge.ssrf;

import okhttp3.HttpUrl;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@Component
public class SsrfValidator {

    private static final int MAX_URL_LENGTH = 2048;
    private static final Pattern IPV4_NUMERIC_SHORTCUT = Pattern.compile("^(0x[0-9a-f]+|\\d+)(\\.((0x[0-9a-f]+)|\\d+)){0,3}$");
    private static final Pattern IPV4_STANDARD = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern IPV4_LEADING_ZERO = Pattern.compile("(^|\\.)0\\d+");

    private final boolean allowDevLoopbackHttp;
    private final DnsResolver dnsResolver;

    @Autowired
    public SsrfValidator(Environment environment) {
        this(
                environment.acceptsProfiles(Profiles.of("dev")) && !environment.acceptsProfiles(Profiles.of("prod")),
                host -> Arrays.asList(InetAddress.getAllByName(host))
        );
    }

    public SsrfValidator(boolean allowDevLoopbackHttp, DnsResolver dnsResolver) {
        this.allowDevLoopbackHttp = allowDevLoopbackHttp;
        this.dnsResolver = dnsResolver;
    }

    public void validateRegistrationUrl(String rawUrl) throws SsrfBlockedException {
        ParsedTarget target = parseAndValidateSyntax(rawUrl);
        // Validate IP literals immediately; for hostnames, also resolve and check all returned IPs.
        resolveAndValidate(target.host(), target.isDevHttp());
    }

    public List<InetAddress> resolveAndValidateForUrl(String rawUrl) throws SsrfBlockedException {
        ParsedTarget target = parseAndValidateSyntax(rawUrl);
        return resolveAndValidate(target.host(), target.isDevHttp());
    }

    public List<InetAddress> resolveAndValidate(String rawHost, boolean isHttpScheme) throws SsrfBlockedException {
        String normalizedHost = stripBrackets(rawHost).toLowerCase(Locale.ROOT);
        while (normalizedHost.endsWith(".")) {
            normalizedHost = normalizedHost.substring(0, normalizedHost.length() - 1);
        }
        if (normalizedHost.isEmpty()) {
            throw new SsrfBlockedException("URL host is empty");
        }

        // Block IPv4-mapped IPv6 literals even if the embedded IPv4 looks public
        if (isIpv6Literal(rawHost)) {
            byte[] literalBytes = parseIpv6LiteralBytes(normalizedHost);
            if (literalBytes != null) {
                if (isDevLoopbackAllowed(isHttpScheme, literalBytes)) {
                    try {
                        return List.of(InetAddress.getByAddress(normalizedHost, literalBytes));
                    } catch (UnknownHostException e) {
                        throw new SsrfBlockedException("Invalid IPv6 loopback literal");
                    }
                }
                if (isBlockedIpv6(literalBytes)) {
                    throw new SsrfBlockedException("Target IPv6 address is blocked by SSRF policy");
                }
                try {
                    return List.of(InetAddress.getByAddress(normalizedHost, literalBytes));
                } catch (UnknownHostException e) {
                    throw new SsrfBlockedException("Invalid IPv6 literal");
                }
            }
            throw new SsrfBlockedException("Invalid IPv6 literal");
        }

        // Block obfuscated IPv4 numeric encodings (decimal, hex, octal, shortened)
        if (IPV4_NUMERIC_SHORTCUT.matcher(normalizedHost).matches()) {
            if (!IPV4_STANDARD.matcher(normalizedHost).matches() || IPV4_LEADING_ZERO.matcher(normalizedHost).find()) {
                throw new SsrfBlockedException("Non-canonical IPv4 literals are blocked by SSRF policy");
            }
            byte[] ipv4 = parseCanonicalIpv4(normalizedHost);
            if (ipv4 == null) {
                throw new SsrfBlockedException("Invalid IPv4 literal");
            }
            if (isDevLoopbackAllowedIpv4(isHttpScheme, ipv4)) {
                try {
                    return List.of(InetAddress.getByAddress(normalizedHost, ipv4));
                } catch (UnknownHostException e) {
                    throw new SsrfBlockedException("Invalid IPv4 loopback literal");
                }
            }
            if (isBlockedIpv4(ipv4)) {
                throw new SsrfBlockedException("Target IPv4 address is blocked by SSRF policy");
            }
            try {
                return List.of(InetAddress.getByAddress(normalizedHost, ipv4));
            } catch (UnknownHostException e) {
                throw new SsrfBlockedException("Invalid IPv4 literal");
            }
        }

        if (!allowDevLoopbackHttp && ("localhost".equals(normalizedHost) || normalizedHost.endsWith(".localhost"))) {
            throw new SsrfBlockedException("Localhost targets are blocked by SSRF policy");
        }

        if (isHttpScheme && !allowDevLoopbackHttp) {
            throw new SsrfBlockedException("Only HTTPS URLs are allowed");
        }

        List<InetAddress> resolved;
        try {
            resolved = dnsResolver.resolve(normalizedHost);
        } catch (UnknownHostException e) {
            throw new SsrfBlockedException("Unable to resolve target host");
        }
        if (resolved == null || resolved.isEmpty()) {
            throw new SsrfBlockedException("Target host resolved to no addresses");
        }

        List<InetAddress> validated = new ArrayList<>(resolved.size());
        for (InetAddress address : resolved) {
            if (address == null) {
                throw new SsrfBlockedException("Target host resolved to null address");
            }
            if (address instanceof Inet4Address) {
                byte[] bytes = address.getAddress();
                if (isDevLoopbackAllowedIpv4(isHttpScheme, bytes)) {
                    validated.add(address);
                    continue;
                }
                if (isHttpScheme) {
                    throw new SsrfBlockedException("HTTP is restricted strictly to loopback in dev profile");
                }
                if (isBlockedIpv4(bytes)) {
                    throw new SsrfBlockedException("Resolved IPv4 address is blocked by SSRF policy");
                }
                validated.add(address);
            } else if (address instanceof Inet6Address) {
                byte[] bytes = address.getAddress();
                if (isDevLoopbackAllowed(isHttpScheme, bytes)) {
                    validated.add(address);
                    continue;
                }
                if (isHttpScheme) {
                    throw new SsrfBlockedException("HTTP is restricted strictly to loopback in dev profile");
                }
                if (isBlockedIpv6(bytes)) {
                    throw new SsrfBlockedException("Resolved IPv6 address is blocked by SSRF policy");
                }
                validated.add(address);
            } else {
                throw new SsrfBlockedException("Unsupported address family");
            }
        }
        return List.copyOf(validated);
    }

    public boolean isDevLoopbackHttpAllowed() {
        return allowDevLoopbackHttp;
    }

    private ParsedTarget parseAndValidateSyntax(String rawUrl) throws SsrfBlockedException {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new SsrfBlockedException("URL is required");
        }
        if (rawUrl.length() > MAX_URL_LENGTH) {
            throw new SsrfBlockedException("URL exceeds maximum length");
        }
        for (int i = 0; i < rawUrl.length(); i++) {
            char c = rawUrl.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                throw new SsrfBlockedException("URL contains invalid control or whitespace characters");
            }
        }

        URI uri;
        try {
            uri = new URI(rawUrl);
        } catch (URISyntaxException e) {
            throw new SsrfBlockedException("Malformed URL");
        }

        if (uri.getRawUserInfo() != null || uri.getRawAuthority() != null && uri.getRawAuthority().contains("@")) {
            throw new SsrfBlockedException("URL userinfo is not allowed");
        }
        if (uri.getFragment() != null) {
            throw new SsrfBlockedException("URL fragments are not allowed");
        }

        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new SsrfBlockedException("URL scheme is required");
        }
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        boolean isHttp = "http".equals(lowerScheme);
        boolean isHttps = "https".equals(lowerScheme);
        if (!isHttps && !(isHttp && allowDevLoopbackHttp)) {
            throw new SsrfBlockedException("Only HTTPS URLs are allowed");
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new SsrfBlockedException("URL host is required");
        }

        HttpUrl okUrl = HttpUrl.parse(rawUrl);
        if (okUrl == null) {
            throw new SsrfBlockedException("URL rejected by HTTP parser");
        }
        if (!okUrl.username().isEmpty() || !okUrl.password().isEmpty()) {
            throw new SsrfBlockedException("URL userinfo is not allowed");
        }
        if (!lowerScheme.equalsIgnoreCase(okUrl.scheme())) {
            throw new SsrfBlockedException("URL scheme mismatch");
        }

        String uriHostNorm = stripBrackets(host).toLowerCase(Locale.ROOT);
        String okHostNorm = stripBrackets(okUrl.host()).toLowerCase(Locale.ROOT);
        if (!uriHostNorm.equals(okHostNorm)) {
            // OkHttp canonicalizes IPv6; allow only if both parse to the exact same 16-byte literal
            byte[] a = parseIpv6LiteralBytes(uriHostNorm);
            byte[] b = parseIpv6LiteralBytes(okHostNorm);
            if (a == null || b == null || !Arrays.equals(a, b)) {
                throw new SsrfBlockedException("URL host parser mismatch");
            }
        }

        return new ParsedTarget(host, isHttp);
    }

    private boolean isDevLoopbackAllowedIpv4(boolean isHttpScheme, byte[] ipv4) {
        return allowDevLoopbackHttp && isHttpScheme && (ipv4[0] & 0xFF) == 127;
    }

    private boolean isDevLoopbackAllowed(boolean isHttpScheme, byte[] ipv6) {
        if (!allowDevLoopbackHttp || !isHttpScheme) {
            return false;
        }
        return isIpv6Loopback(ipv6);
    }

    static boolean isBlockedIpv4(byte[] b) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        // 0.0.0.0/8
        if (b0 == 0) return true;
        // 10.0.0.0/8
        if (b0 == 10) return true;
        // 100.64.0.0/10
        if (b0 == 100 && (b1 & 0xC0) == 64) return true;
        // 127.0.0.0/8
        if (b0 == 127) return true;
        // 169.254.0.0/16 (link-local & cloud metadata)
        if (b0 == 169 && b1 == 254) return true;
        // 172.16.0.0/12
        if (b0 == 172 && (b1 & 0xF0) == 16) return true;
        // 192.168.0.0/16
        if (b0 == 192 && b1 == 168) return true;
        // 224.0.0.0/4 (multicast)
        if ((b0 & 0xF0) == 224) return true;
        // 240.0.0.0/4 (reserved / broadcast)
        if ((b0 & 0xF0) == 240) return true;
        return false;
    }

    static boolean isBlockedIpv6(byte[] b) {
        // ::/128 (unspecified)
        if (isAllZero(b, 0, 16)) return true;
        // ::1/128 (loopback)
        if (isIpv6Loopback(b)) return true;
        // ::ffff:0:0/96 (IPv4-mapped IPv6)
        if (isAllZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) return true;
        // 64:ff9b::/96 (NAT64 well-known prefix)
        if ((b[0] & 0xFF) == 0x00 && (b[1] & 0xFF) == 0x64
                && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B
                && isAllZero(b, 4, 8)) return true;
        // 64:ff9b:1::/48 (NAT64 local-use prefix)
        if ((b[0] & 0xFF) == 0x00 && (b[1] & 0xFF) == 0x64
                && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B
                && (b[4] & 0xFF) == 0x00 && (b[5] & 0xFF) == 0x01) return true;
        // fc00::/7 (ULA)
        if ((b[0] & 0xFE) == 0xFC) return true;
        // fe80::/10 (link-local)
        if ((b[0] & 0xFF) == 0xFE && (b[1] & 0xC0) == 0x80) return true;
        // ff00::/8 (multicast)
        if ((b[0] & 0xFF) == 0xFF) return true;
        return false;
    }

    private static boolean isIpv6Loopback(byte[] b) {
        return isAllZero(b, 0, 15) && b[15] == 1;
    }

    private static boolean isAllZero(byte[] b, int offset, int length) {
        for (int i = offset; i < offset + length; i++) {
            if (b[i] != 0) return false;
        }
        return true;
    }

    private static boolean isIpv6Literal(String host) {
        return host.startsWith("[") && host.endsWith("]") || host.contains(":");
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static byte[] parseCanonicalIpv4(String s) {
        String[] parts = s.split("\\.");
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            int val;
            try {
                val = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return null;
            }
            if (val < 0 || val > 255) return null;
            out[i] = (byte) val;
        }
        return out;
    }

    // Pure textual IPv6 parser so ::ffff:127.0.0.1 is NOT silently collapsed to 4-byte IPv4.
    private static byte[] parseIpv6LiteralBytes(String raw) {
        String s = stripBrackets(raw);
        int zoneIdx = s.indexOf('%');
        if (zoneIdx >= 0) {
            return null;
        }
        // Handle trailing embedded IPv4 dotted quad (e.g. ::ffff:127.0.0.1)
        int lastColon = s.lastIndexOf(':');
        if (lastColon >= 0 && s.indexOf('.', lastColon) >= 0) {
            String ipv4Part = s.substring(lastColon + 1);
            byte[] v4 = parseCanonicalIpv4(ipv4Part);
            if (v4 == null) return null;
            int g1 = ((v4[0] & 0xFF) << 8) | (v4[1] & 0xFF);
            int g2 = ((v4[2] & 0xFF) << 8) | (v4[3] & 0xFF);
            s = s.substring(0, lastColon + 1)
                    + Integer.toHexString(g1) + ":" + Integer.toHexString(g2);
        }

        String[] halves = s.split("::", -1);
        if (halves.length > 2) return null;

        int[] groups = new int[8];
        if (halves.length == 1) {
            String[] parts = halves[0].split(":", -1);
            if (parts.length != 8) return null;
            for (int i = 0; i < 8; i++) {
                Integer val = parseHexGroup(parts[i]);
                if (val == null) return null;
                groups[i] = val;
            }
        } else {
            String[] left = halves[0].isEmpty() ? new String[0] : halves[0].split(":", -1);
            String[] right = halves[1].isEmpty() ? new String[0] : halves[1].split(":", -1);
            if (left.length + right.length > 7) return null;
            for (int i = 0; i < left.length; i++) {
                Integer val = parseHexGroup(left[i]);
                if (val == null) return null;
                groups[i] = val;
            }
            int rightStart = 8 - right.length;
            for (int i = 0; i < right.length; i++) {
                Integer val = parseHexGroup(right[i]);
                if (val == null) return null;
                groups[rightStart + i] = val;
            }
        }

        byte[] out = new byte[16];
        for (int i = 0; i < 8; i++) {
            out[i * 2] = (byte) ((groups[i] >> 8) & 0xFF);
            out[i * 2 + 1] = (byte) (groups[i] & 0xFF);
        }
        return out;
    }

    private static Integer parseHexGroup(String group) {
        if (group.isEmpty() || group.length() > 4) return null;
        try {
            int val = Integer.parseInt(group, 16);
            return (val >= 0 && val <= 0xFFFF) ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record ParsedTarget(String host, boolean isDevHttp) {
    }
}
