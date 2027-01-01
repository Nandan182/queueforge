package io.queueforge.ssrf;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

@FunctionalInterface
public interface DnsResolver {
    List<InetAddress> resolve(String hostname) throws UnknownHostException;
}
