package io.queueforge.api;

import io.queueforge.security.AuthenticatedApiKey;
import io.queueforge.service.DeliveryService;
import io.queueforge.service.DeliveryService.DeliveryDetail;
import io.queueforge.service.DeliveryService.DeliverySummary;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/deliveries")
@ConditionalOnExpression("('${app.role:all}' == 'all' || '${app.role:all}' == 'api') && '${app.cli:}'.trim().isEmpty()")
public class DeliveryController {

    private final DeliveryService deliveryService;

    public DeliveryController(DeliveryService deliveryService) {
        this.deliveryService = deliveryService;
    }

    @GetMapping
    public List<DeliverySummary> list(
            @AuthenticationPrincipal AuthenticatedApiKey principal,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "endpoint_id", required = false) UUID endpointId
    ) {
        return deliveryService.list(principal.id(), status, endpointId);
    }

    @GetMapping("/{id}")
    public DeliveryDetail get(
            @AuthenticationPrincipal AuthenticatedApiKey principal,
            @PathVariable UUID id
    ) {
        return deliveryService.get(principal.id(), id);
    }

    @PostMapping("/{id}/replay")
    public DeliverySummary replay(
            @AuthenticationPrincipal AuthenticatedApiKey principal,
            @PathVariable UUID id
    ) {
        return deliveryService.replay(principal.id(), id);
    }
}
