package io.queueforge.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.queueforge.receiver.DemoReceiverCondition;
import io.queueforge.receiver.DemoReceiverController;
import io.queueforge.service.AdminService;
import io.queueforge.service.EventService;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.UUID;

@Controller
@RequestMapping("/admin/receiver")
@Conditional(DemoReceiverCondition.class)
public class AdminReceiverController {

    private final DemoReceiverController receiver;
    private final AdminService adminService;
    private final EventService eventService;
    private final ObjectMapper objectMapper;

    public AdminReceiverController(
            DemoReceiverController receiver,
            AdminService adminService,
            EventService eventService,
            ObjectMapper objectMapper
    ) {
        this.receiver = receiver;
        this.adminService = adminService;
        this.eventService = eventService;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public String panel(Model model) {
        model.addAttribute("status", receiver.status());
        model.addAttribute("apiKeys", adminService.listApiKeys());
        return "admin/receiver";
    }

    @PostMapping("/mode")
    public String setMode(
            @RequestParam("mode") String mode,
            @RequestParam(value = "delay_ms", required = false) Long delayMs,
            @RequestParam(value = "fail_count", required = false) Integer failCount,
            @RequestParam(value = "signing_secret", required = false) String signingSecret,
            RedirectAttributes flash
    ) {
        try {
            // Only overwrite signing secret when explicitly provided so blank keeps current secret.
            String secretToSet = (signingSecret == null || signingSecret.isBlank()) ? null : signingSecret.trim();
            receiver.configure(mode, delayMs, failCount, secretToSet);
            flash.addFlashAttribute("flashSuccess", "Demo receiver mode updated to " + mode.toUpperCase(java.util.Locale.ROOT) + ".");
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute("flashError", "Invalid mode selected.");
        }
        return "redirect:/admin/receiver";
    }

    @PostMapping("/reset")
    public String reset(RedirectAttributes flash) {
        receiver.resetState();
        flash.addFlashAttribute("flashSuccess", "Demo receiver receipts cleared and mode reset to SUCCEED.");
        return "redirect:/admin/receiver";
    }

    @PostMapping("/send-test")
    public String sendTestEvent(
            @RequestParam("api_key_id") UUID apiKeyId,
            @RequestParam(value = "event_type", defaultValue = "demo.test") String eventType,
            @RequestParam(value = "payload_json", defaultValue = "{\"source\":\"admin-panel\",\"message\":\"hello\"}") String payloadJson,
            RedirectAttributes flash
    ) {
        try {
            boolean keyActive = adminService.listApiKeys().stream()
                    .anyMatch(k -> k.id().equals(apiKeyId) && k.active());
            if (!keyActive) {
                flash.addFlashAttribute("flashError", "Select an active API key.");
                return "redirect:/admin/receiver";
            }
            var node = objectMapper.readTree(payloadJson);
            String idemKey = "admin-test-" + UUID.randomUUID();
            var res = eventService.ingestEvent(apiKeyId, idemKey, eventType, node);
            var bodyNode = objectMapper.readTree(res.responseBody());
            int deliveries = bodyNode.get("deliveries_created").asInt();
            flash.addFlashAttribute("flashSuccess",
                    "Test event queued (event_id=" + bodyNode.get("event_id").asText()
                            + ", deliveries_created=" + deliveries + ").");
        } catch (io.queueforge.api.ApiExceptions.BadRequestException
                 | io.queueforge.api.ApiExceptions.PayloadTooLargeException e) {
            flash.addFlashAttribute("flashError", e.getMessage());
        } catch (Exception e) {
            flash.addFlashAttribute("flashError", "Invalid JSON payload or event input.");
        }
        return "redirect:/admin/receiver";
    }
}
