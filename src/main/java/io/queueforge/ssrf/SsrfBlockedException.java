package io.queueforge.ssrf;

import java.net.UnknownHostException;

public class SsrfBlockedException extends UnknownHostException {

    public SsrfBlockedException(String message) {
        super(message);
    }
}
