package com.umameats.fulfillment;

import com.umameats.service.OrderService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Provider callbacks. Uber rejects a bad signature. DoorDash classic stays a
 * 200 until its Canada keys exist, so an empty probe cannot wedge Uber retries.
 */
@RestController
@RequestMapping("/api/v1/orders/fulfillment/webhooks")
public class FulfillmentWebhookController {

    private final List<FulfillmentProvider> providers;
    private final OrderService orderService;

    public FulfillmentWebhookController(List<FulfillmentProvider> providers, OrderService orderService) {
        this.providers = providers;
        this.orderService = orderService;
    }

    @PostMapping("/uber")
    public ResponseEntity<Void> uber(
            @RequestBody String body,
            @RequestHeader(value = "x-uber-signature", required = false) String signature
    ) {
        FulfillmentProvider uber = provider(ProviderId.UBER_DIRECT);
        try {
            uber.parseWebhook(body, signature).ifPresent(orderService::applyCourierUpdate);
        } catch (CourierProviderException e) {
            return ResponseEntity.status(401).build();
        }
        return ResponseEntity.ok().build();
    }

    @PostMapping("/doordash")
    public ResponseEntity<Void> doordash(
            @RequestBody String body,
            @RequestHeader(value = "x-doordash-signature", required = false) String signature
    ) {
        FulfillmentProvider doorDash = provider(ProviderId.DOORDASH_DRIVE);
        if (!doorDash.configured()) {
            return ResponseEntity.ok().build();
        }
        doorDash.parseWebhook(body, signature).ifPresent(orderService::applyCourierUpdate);
        return ResponseEntity.ok().build();
    }

    private FulfillmentProvider provider(ProviderId id) {
        return providers.stream()
                .filter(provider -> provider.id() == id)
                .findFirst()
                .orElseThrow(() -> new CourierProviderException(id + " adapter missing"));
    }
}
