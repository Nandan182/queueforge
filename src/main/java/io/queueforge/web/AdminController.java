package io.queueforge.web;

import io.queueforge.api.ApiExceptions.BadRequestException;
import io.queueforge.api.ApiExceptions.ConflictException;
import io.queueforge.api.ApiExceptions.NotFoundException;
import io.queueforge.service.AdminService;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.List;
import java.util.UUID;

@Controller
@RequestMapping("/admin")
@Conditional(WebUiCondition.class)
public class AdminController {

    private final AdminService adminService;

    public AdminController(AdminService adminService) {
        this.adminService = adminService;
    }

    @GetMapping
    public String dashboard(Model model) {
        model.addAttribute("summary", adminService.getDashboardSummary());
        return "admin/dashboard";
    }

    @GetMapping(value = "/api/summary", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public AdminService.DashboardSummary summaryJson() {
        return adminService.getDashboardSummary();
    }

    @GetMapping("/deliveries")
    public String deliveries(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "api_key_id", required = false) UUID apiKeyId,
            @RequestParam(value = "endpoint_id", required = false) UUID endpointId,
            Model model
    ) {
        model.addAttribute("deliveries", adminService.listDeliveries(status, apiKeyId, endpointId));
        model.addAttribute("apiKeys", adminService.listApiKeys());
        model.addAttribute("endpoints", adminService.listEndpoints());
        model.addAttribute("selectedStatus", status == null ? "" : status);
        model.addAttribute("selectedApiKeyId", apiKeyId);
        model.addAttribute("selectedEndpointId", endpointId);
        return "admin/deliveries";
    }

    @GetMapping("/deliveries/{id}")
    public String deliveryDetail(@PathVariable UUID id, Model model) {
        try {
            model.addAttribute("detail", adminService.getDeliveryDetail(id));
            return "admin/delivery-detail";
        } catch (NotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Delivery not found");
        }
    }

    @PostMapping("/deliveries/{id}/replay")
    public String replayFromDetail(@PathVariable UUID id, RedirectAttributes flash) {
        try {
            adminService.replaySingle(id);
            flash.addFlashAttribute("flashSuccess", "Delivery re-queued for retry.");
        } catch (ConflictException | NotFoundException e) {
            flash.addFlashAttribute("flashError", e.getMessage());
        }
        return "redirect:/admin/deliveries/" + id;
    }

    @GetMapping("/endpoints")
    public String endpoints(Model model) {
        model.addAttribute("endpoints", adminService.listEndpoints());
        model.addAttribute("apiKeys", adminService.listApiKeys());
        return "admin/endpoints";
    }

    @PostMapping("/endpoints")
    public String createEndpoint(
            @RequestParam("api_key_id") UUID apiKeyId,
            @RequestParam("url") String url,
            @RequestParam(value = "description", required = false) String description,
            @RequestParam(value = "event_types", required = false) String eventTypesCsv,
            RedirectAttributes flash
    ) {
        try {
            var created = adminService.createEndpoint(apiKeyId, url, description, eventTypesCsv);
            flash.addFlashAttribute("flashSuccess", "Endpoint registered. Copy its signing secret below — it will not be shown again.");
            flash.addFlashAttribute("oneTimeSecret", created.secret());
            flash.addFlashAttribute("oneTimeSecretEndpointId", created.endpoint().id().toString());
        } catch (BadRequestException e) {
            flash.addFlashAttribute("flashError", e.getMessage());
        }
        return "redirect:/admin/endpoints";
    }

    @PostMapping("/endpoints/{id}/deactivate")
    public String deactivateEndpoint(@PathVariable UUID id, RedirectAttributes flash) {
        try {
            var res = adminService.deactivateEndpoint(id);
            flash.addFlashAttribute("flashSuccess",
                    "Endpoint deactivated. " + res.deadLetteredDeliveries() + " pending delivery(ies) moved to Dead Letter.");
        } catch (NotFoundException e) {
            flash.addFlashAttribute("flashError", "Endpoint not found.");
        }
        return "redirect:/admin/endpoints";
    }

    @PostMapping("/endpoints/{id}/rotate-secret")
    public String rotateSecret(@PathVariable UUID id, RedirectAttributes flash) {
        try {
            var res = adminService.rotateEndpointSecret(id);
            flash.addFlashAttribute("flashSuccess", "Signing secret rotated. Copy the new secret below — it will not be shown again.");
            flash.addFlashAttribute("oneTimeSecret", res.secret());
            flash.addFlashAttribute("oneTimeSecretEndpointId", res.endpointId().toString());
        } catch (NotFoundException e) {
            flash.addFlashAttribute("flashError", "Endpoint not found.");
        }
        return "redirect:/admin/endpoints";
    }

    @GetMapping("/dlq")
    public String dlq(Model model) {
        model.addAttribute("dlqItems", adminService.listDlq());
        return "admin/dlq";
    }

    @PostMapping("/dlq/{id}/replay")
    public String replaySingleDlq(@PathVariable UUID id, RedirectAttributes flash) {
        try {
            adminService.replaySingle(id);
            flash.addFlashAttribute("flashSuccess", "Delivery moved back to PENDING for retry.");
        } catch (ConflictException | NotFoundException e) {
            flash.addFlashAttribute("flashError", e.getMessage());
        }
        return "redirect:/admin/dlq";
    }

    @PostMapping("/dlq/replay-bulk")
    public String replayBulk(
            @RequestParam(value = "delivery_ids", required = false) List<UUID> deliveryIds,
            @RequestParam(value = "all_eligible", defaultValue = "false") boolean allEligible,
            RedirectAttributes flash
    ) {
        if (!allEligible && (deliveryIds == null || deliveryIds.isEmpty())) {
            flash.addFlashAttribute("flashError", "Select at least one delivery or choose Replay all eligible.");
            return "redirect:/admin/dlq";
        }
        var result = adminService.replayBulk(deliveryIds, allEligible);
        flash.addFlashAttribute("flashSuccess",
                "Replayed " + result.replayedCount() + " delivery(ies)"
                        + (result.skippedCount() > 0 ? " (" + result.skippedCount() + " skipped: inactive endpoint or non-DLQ state)." : "."));
        return "redirect:/admin/dlq";
    }
}
