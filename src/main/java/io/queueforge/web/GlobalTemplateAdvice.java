package io.queueforge.web;

import io.queueforge.receiver.DemoReceiverController;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

@ControllerAdvice(basePackages = "io.queueforge.web")
public class GlobalTemplateAdvice {

    private final boolean devReceiverEnabled;

    public GlobalTemplateAdvice(ObjectProvider<DemoReceiverController> receiverProvider) {
        this.devReceiverEnabled = receiverProvider.getIfAvailable() != null;
    }

    @ModelAttribute("devReceiverEnabled")
    public boolean devReceiverEnabled() {
        return devReceiverEnabled;
    }

    @ModelAttribute("currentPath")
    public String currentPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null ? "/" : uri;
    }
}
