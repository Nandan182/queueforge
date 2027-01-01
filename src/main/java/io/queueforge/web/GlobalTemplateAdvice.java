package io.queueforge.web;

import io.queueforge.receiver.DemoReceiverController;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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

    @ModelAttribute("isAdminSignedIn")
    public boolean isAdminSignedIn() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null
                && auth.isAuthenticated()
                && !(auth instanceof AnonymousAuthenticationToken)
                && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    @ModelAttribute("currentPath")
    public String currentPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null ? "/" : uri;
    }
}
