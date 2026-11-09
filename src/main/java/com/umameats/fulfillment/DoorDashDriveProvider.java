package com.umameats.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.umameats.model.OrderStatus;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;

/**
 * DoorDash Drive classic for Canada. Inactive until the three classic keys exist.
 * The status map is the contract the live adapter will fill. Create does not
 * call DoorDash until those keys are present.
 */
@Component
@Order(2)
public class DoorDashDriveProvider implements FulfillmentProvider {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public ProviderId id() {
        return ProviderId.DOORDASH_DRIVE;
    }

    @Override
    public boolean configured() {
        return present("DOORDASH_DRIVE_DEVELOPER_ID")
                && present("DOORDASH_DRIVE_KEY_ID")
                && present("DOORDASH_DRIVE_SIGNING_SECRET");
    }

    @Override
    public CourierDelivery create(CreateDeliveryRequest request) {
        throw new CourierProviderException("DoorDash Drive classic is not configured");
    }

    @Override
    public void cancel(String providerDeliveryId) {
        throw new CourierProviderException("DoorDash Drive classic is not configured");
    }

    @Override
    public Optional<CourierUpdate> parseWebhook(String rawBody, String signature) {
        if (!configured()) {
            return Optional.empty();
        }
        try {
            JsonNode root = JSON.readTree(rawBody);
            String event = text(root, "event_name");
            if (event == null) {
                event = text(root, "event_category");
            }
            Mapped mapped = mapEvent(event);
            String orderId = text(root, "external_delivery_id");
            if (orderId == null) {
                return Optional.empty();
            }
            String deliveryId = text(root, "delivery_id");
            if (deliveryId == null) {
                deliveryId = text(root, "support_reference");
            }
            return Optional.of(new CourierUpdate(
                    text(root, "event_id"),
                    orderId,
                    deliveryId,
                    ProviderId.DOORDASH_DRIVE,
                    mapped.shared(),
                    mapped.orderStatus(),
                    text(root.path("dasher"), "name"),
                    text(root.path("dasher"), "phone_number"),
                    text(root, "tracking_url"),
                    null,
                    null,
                    null,
                    mapped.terminalFailure()
            ));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Drive classic event name onto the same statuses Uber uses.
     */
    public static Mapped mapEvent(String eventName) {
        String event = eventName == null ? "" : eventName.trim().toUpperCase(Locale.ROOT);
        return switch (event) {
            case "DASHER_CONFIRMED" -> new Mapped("COURIER_ASSIGNED", null, false);
            case "DASHER_ENROUTE_TO_PICKUP" -> new Mapped("EN_ROUTE_TO_PICKUP", OrderStatus.DRIVER_EN_ROUTE_TO_STORE, false);
            case "DASHER_CONFIRMED_STORE_ARRIVAL" -> new Mapped("ARRIVED_AT_PICKUP", OrderStatus.PICKING_UP, false);
            case "DASHER_PICKED_UP" -> new Mapped("PICKED_UP", OrderStatus.PICKED_UP, false);
            case "DASHER_ENROUTE_TO_DROPOFF" -> new Mapped("EN_ROUTE_TO_DROPOFF", OrderStatus.OUT_FOR_DELIVERY, false);
            case "DASHER_DROPPED_OFF" -> new Mapped("DELIVERED", OrderStatus.DELIVERED, false);
            case "DELIVERY_CANCELLED", "DELIVERY_CANCELED" -> new Mapped("CANCELED", null, true);
            default -> new Mapped(null, null, false);
        };
    }

    private static boolean present(String env) {
        String value = System.getenv(env);
        return value != null && !value.isBlank();
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || !node.hasNonNull(field)) {
            return null;
        }
        String value = node.get(field).asText();
        return value == null || value.isBlank() ? null : value;
    }

    public record Mapped(String shared, OrderStatus orderStatus, boolean terminalFailure) {
    }
}
