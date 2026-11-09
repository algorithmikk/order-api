package com.umameats.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.umameats.model.OrderStatus;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

/**
 * Uber Direct webhook signature and status map. No HTTP.
 */
public final class UberWebhookParser {

    private static final ObjectMapper JSON = new ObjectMapper();

    private UberWebhookParser() {
    }

    public static boolean signatureMatches(String rawBody, String signatureHeader, String signingKey) {
        if (rawBody == null || signatureHeader == null || signingKey == null || signingKey.isBlank()) {
            return false;
        }
        String presented = signatureHeader.trim();
        int eq = presented.indexOf('=');
        if (eq > 0 && presented.regionMatches(true, 0, "sha256", 0, 6)) {
            presented = presented.substring(eq + 1).trim();
        }
        byte[] expected = hmac(signingKey, rawBody);
        byte[] actual;
        try {
            actual = HexFormat.of().parseHex(presented);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(expected, actual);
    }

    public static Optional<CourierUpdate> parse(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = JSON.readTree(rawBody);
            JsonNode data = root.path("data");
            if (data.isMissingNode() || data.isNull()) {
                data = root;
            }
            String externalId = text(data, "external_id");
            if (externalId == null) {
                externalId = text(root, "external_id");
            }
            if (externalId == null || externalId.isBlank()) {
                return Optional.empty();
            }
            String status = text(data, "status");
            if (status == null) {
                status = text(root, "status");
            }
            boolean imminent = data.path("courier_imminent").asBoolean(false);
            Mapped mapped = mapStatus(status, imminent);
            JsonNode courier = data.path("courier");
            JsonNode location = courier.path("location");
            if (location.isMissingNode() || location.isNull()) {
                location = data.path("location");
            }
            Double lat = location.hasNonNull("lat") ? location.get("lat").asDouble() : null;
            Double lng = location.hasNonNull("lng") ? location.get("lng").asDouble() : null;
            Long fee = data.hasNonNull("fee") ? data.get("fee").asLong() : null;
            return Optional.of(new CourierUpdate(
                    text(root, "id"),
                    externalId,
                    firstText(data, "id", text(root, "delivery_id")),
                    ProviderId.UBER_DIRECT,
                    mapped.shared(),
                    mapped.orderStatus(),
                    text(courier, "name"),
                    firstText(courier, "phone_number", text(courier, "phone")),
                    firstText(data, "tracking_url", text(root, "tracking_url")),
                    lat,
                    lng,
                    fee,
                    mapped.terminalFailure()
            ));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Uber Direct delivery status onto the shared courier state and the existing order status.
     * Pending, canceled, and returned do not move {@link OrderStatus}.
     */
    public static Mapped mapStatus(String uberStatus, boolean courierImminent) {
        String status = uberStatus == null ? "" : uberStatus.trim().toLowerCase(Locale.ROOT);
        return switch (status) {
            case "pending" -> new Mapped("CREATED", null, false);
            case "pickup" -> courierImminent
                    ? new Mapped("ARRIVED_AT_PICKUP", OrderStatus.PICKING_UP, false)
                    : new Mapped("EN_ROUTE_TO_PICKUP", OrderStatus.DRIVER_EN_ROUTE_TO_STORE, false);
            case "pickup_complete" -> new Mapped("PICKED_UP", OrderStatus.PICKED_UP, false);
            case "dropoff" -> courierImminent
                    ? new Mapped("ARRIVED_AT_DROPOFF", OrderStatus.OUT_FOR_DELIVERY, false)
                    : new Mapped("EN_ROUTE_TO_DROPOFF", OrderStatus.OUT_FOR_DELIVERY, false);
            case "delivered" -> new Mapped("DELIVERED", OrderStatus.DELIVERED, false);
            case "canceled", "cancelled" -> new Mapped("CANCELED", null, true);
            case "returned" -> new Mapped("RETURNING", null, true);
            default -> new Mapped(status.isBlank() ? null : status.toUpperCase(Locale.ROOT), null, false);
        };
    }

    private static byte[] hmac(String key, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new CourierProviderException("Uber webhook signature failed");
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || !node.hasNonNull(field)) {
            return null;
        }
        String value = node.get(field).asText();
        return value == null || value.isBlank() ? null : value;
    }

    private static String firstText(JsonNode node, String field, String fallback) {
        String value = text(node, field);
        return value != null ? value : fallback;
    }

    public record Mapped(String shared, OrderStatus orderStatus, boolean terminalFailure) {
    }
}
