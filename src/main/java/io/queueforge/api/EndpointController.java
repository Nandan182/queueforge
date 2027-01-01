package io.queueforge.api;

import io.queueforge.security.AuthenticatedApiKey;
import io.queueforge.service.EndpointService;
import io.queueforge.service.EndpointService.CreateEndpointRequest;
import io.queueforge.service.EndpointService.CreatedEndpointResponse;
import io.queueforge.service.EndpointService.DeactivateEndpointResponse;
import io.queueforge.service.EndpointService.EndpointView;
import io.queueforge.service.EndpointService.RotateSecretResponse;
import io.queueforge.service.EndpointService.UpdateEndpointRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/endpoints")
@ConditionalOnExpression("('${app.role:all}' == 'all' || '${app.role:all}' == 'api') && '${app.cli:}'.trim().isEmpty()")
public class EndpointController {

    private final EndpointService endpointService;

    public EndpointController(EndpointService endpointService) {
        this.endpointService = endpointService;
    }

    @PostMapping
    public ResponseEntity<CreatedEndpointResponse> create(
            @AuthenticationPrincipal AuthenticatedApiKey principal,
            @RequestBody CreateEndpointRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(endpointService.create(principal.id(), request));
    }

    @GetMapping
    public List<EndpointView> list(@AuthenticationPrincipal AuthenticatedApiKey principal) {
        return endpointService.list(principal.id());
    }

    @GetMapping("/{id}")
    public EndpointView get(
            @AuthenticationPrincipal AuthenticatedApiKey principal,
            @PathVariable UUID id
    ) {
        return endpointService.get(principal.id(), id);
    }

    @PatchMapping("/{id}")
    public EndpointView update(
            @AuthenticationPrincipal AuthenticatedApiKey principal,
            @PathVariable UUID id,
            @RequestBody UpdateEndpointRequest request
    ) {
        return endpointService.update(principal.id(), id, request);
    }

    @PostMapping("/{id}/rotate-secret")
    public RotateSecretResponse rotateSecret(
            @AuthenticationPrincipal AuthenticatedApiKey principal,
            @PathVariable UUID id
    ) {
        return endpointService.rotateSecret(principal.id(), id);
    }

    @DeleteMapping("/{id}")
    public DeactivateEndpointResponse deactivate(
            @AuthenticationPrincipal AuthenticatedApiKey principal,
            @PathVariable UUID id
    ) {
        return endpointService.deactivate(principal.id(), id);
    }
}
