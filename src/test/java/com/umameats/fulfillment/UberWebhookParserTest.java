package com.umameats.fulfillment;

import com.umameats.model.OrderStatus;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UberWebhookParserTest {

    private static final String BODY = """
            {
              "id": "evt_1",
              "kind": "event.delivery_status",
              "data": {
                "id": "del_1",
                "status": "pickup",
                "courier_imminent": false,
                "external_id": "order-1",
                "tracking_url": "https://uber.example/track",
                "fee": 999,
                "courier": {
                  "name": "Alex",
                  "phone_number": "+14165550100",
                  "location": { "lat": 43.65, "lng": -79.38 }
                }
              }
            }
            """;

    @Test
    void signatureMatchesTheRawBody() throws Exception {
        String key = "sandbox-signing-key";
        String signature = hexHmac(key, BODY);

        assertTrue(UberWebhookParser.signatureMatches(BODY, signature, key));
        assertTrue(UberWebhookParser.signatureMatches(BODY, "sha256=" + signature, key));
        assertFalse(UberWebhookParser.signatureMatches(BODY, signature, "other-key"));
        assertFalse(UberWebhookParser.signatureMatches(BODY, null, key));
    }

    @Test
    void pickupMapsOntoTheExistingEnRouteStatus() {
        CourierUpdate update = UberWebhookParser.parse(BODY).orElseThrow();

        assertEquals("order-1", update.externalOrderId());
        assertEquals("del_1", update.providerDeliveryId());
        assertEquals("evt_1", update.eventId());
        assertEquals(OrderStatus.DRIVER_EN_ROUTE_TO_STORE, update.orderStatus());
        assertEquals("EN_ROUTE_TO_PICKUP", update.sharedStatus());
        assertEquals("Alex", update.courierName());
        assertEquals("+14165550100", update.courierPhone());
        assertEquals(43.65, update.lat());
        assertEquals(-79.38, update.lng());
        assertEquals(999L, update.feeCents());
        assertFalse(update.terminalFailure());
    }

    @Test
    void imminentPickupAndDeliveredAndCanceled() {
        assertEquals(OrderStatus.PICKING_UP, UberWebhookParser.mapStatus("pickup", true).orderStatus());
        assertEquals(OrderStatus.PICKED_UP, UberWebhookParser.mapStatus("pickup_complete", false).orderStatus());
        assertEquals(OrderStatus.OUT_FOR_DELIVERY, UberWebhookParser.mapStatus("dropoff", false).orderStatus());
        assertEquals(OrderStatus.OUT_FOR_DELIVERY, UberWebhookParser.mapStatus("dropoff", true).orderStatus());
        assertEquals("ARRIVED_AT_DROPOFF", UberWebhookParser.mapStatus("dropoff", true).shared());
        assertEquals(OrderStatus.DELIVERED, UberWebhookParser.mapStatus("delivered", false).orderStatus());

        UberWebhookParser.Mapped pending = UberWebhookParser.mapStatus("pending", false);
        assertEquals("CREATED", pending.shared());
        assertEquals(null, pending.orderStatus());

        UberWebhookParser.Mapped canceled = UberWebhookParser.mapStatus("canceled", false);
        assertEquals(null, canceled.orderStatus());
        assertTrue(canceled.terminalFailure());
    }

    @Test
    void phoneNumbersBecomeE164() {
        assertEquals("+14165550100", UberDirectProvider.e164("4165550100"));
        assertEquals("+14165550100", UberDirectProvider.e164("14165550100"));
        assertEquals("+14165550100", UberDirectProvider.e164("+14165550100"));
        assertThrows(CourierProviderException.class, () -> UberDirectProvider.e164("555"));
    }

    @Test
    void payloadWithoutAnOrderIdIsIgnored() {
        Optional<CourierUpdate> update = UberWebhookParser.parse("{\"id\":\"evt_2\",\"data\":{\"status\":\"pickup\"}}");
        assertTrue(update.isEmpty());
    }

    private static String hexHmac(String key, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }
}
