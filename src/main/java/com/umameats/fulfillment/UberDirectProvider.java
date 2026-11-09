package com.umameats.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Uber Direct sandbox or production, selected by which keys are loaded.
 * This deploy loads the sandbox keys in {@code prod/uber-direct} and does not
 * call Uber while {@code fulfillment.external.enabled} is false.
 */
@Component
@Order(1)
public class UberDirectProvider implements FulfillmentProvider {

    private static final URI TOKEN_URI = URI.create("https://auth.uber.com/oauth/v2/token");
    private static final String API = "https://api.uber.com/v1/customers/";

    private final UberCredentials credentials;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String accessToken;
    private Instant accessTokenExpiry = Instant.EPOCH;

    public UberDirectProvider(UberCredentials credentials) {
        this.credentials = credentials;
    }

    @Override
    public ProviderId id() {
        return ProviderId.UBER_DIRECT;
    }

    @Override
    public boolean configured() {
        return credentials.configured();
    }

    @Override
    public CourierDelivery create(CreateDeliveryRequest request) {
        if (!configured()) {
            throw new CourierProviderException("Uber Direct is not configured");
        }
        String token = token();
        ObjectNode quoteBody = json.createObjectNode();
        quoteBody.put("pickup_address", addressJson(
                request.pickupStreet(), null, request.pickupCity(), request.pickupState(),
                request.pickupZip(), request.pickupCountry()));
        quoteBody.put("dropoff_address", addressJson(
                request.dropoffStreet(), request.dropoffUnit(), request.dropoffCity(), request.dropoffState(),
                request.dropoffZip(), request.dropoffCountry()));
        if (request.pickupLat() != null && request.pickupLng() != null) {
            quoteBody.put("pickup_latitude", request.pickupLat());
            quoteBody.put("pickup_longitude", request.pickupLng());
        }
        if (request.dropoffLat() != null && request.dropoffLng() != null) {
            quoteBody.put("dropoff_latitude", request.dropoffLat());
            quoteBody.put("dropoff_longitude", request.dropoffLng());
        }
        JsonNode quote = post(customerPath("delivery_quotes"), token, quoteBody, request.orderId() + ":quote");
        String quoteId = quote.path("id").asText(null);
        if (quoteId == null || quoteId.isBlank()) {
            throw new CourierProviderException("Uber Direct quote returned no id");
        }

        ObjectNode body = quoteBody.deepCopy();
        body.put("quote_id", quoteId);
        body.put("pickup_name", blankTo(request.pickupName(), "Restaurant"));
        body.put("pickup_phone_number", e164(request.pickupPhone()));
        body.put("dropoff_name", blankTo(request.dropoffName(), "Customer"));
        body.put("dropoff_phone_number", e164(request.dropoffPhone()));
        body.put("external_id", request.orderId());
        if (request.dropoffNotes() != null && !request.dropoffNotes().isBlank()) {
            body.put("dropoff_notes", request.dropoffNotes());
        }
        if (request.tipCents() != null && request.tipCents() > 0) {
            body.put("tip", request.tipCents());
        }
        if (request.pin() != null && !request.pin().isBlank()) {
            ObjectNode pin = body.putObject("dropoff_verification").putObject("pincode");
            pin.put("enabled", true);
            pin.put("value", request.pin());
        }
        ArrayNode items = body.putArray("manifest_items");
        if (request.items() != null) {
            for (CreateDeliveryRequest.Item item : request.items()) {
                ObjectNode row = items.addObject();
                row.put("name", item.name() == null || item.name().isBlank() ? "Item" : item.name());
                row.put("quantity", Math.max(1, item.quantity()));
                row.put("size", "small");
            }
        }
        if (items.isEmpty()) {
            ObjectNode row = items.addObject();
            row.put("name", "Order");
            row.put("quantity", 1);
            row.put("size", "small");
        }
        JsonNode created = post(customerPath("deliveries"), token, body, request.orderId() + ":create");
        return new CourierDelivery(
                ProviderId.UBER_DIRECT,
                created.path("id").asText(null),
                quoteId,
                created.hasNonNull("fee") ? created.get("fee").asLong() : quote.path("fee").asLong(0),
                quote.path("expires").asText(null),
                created.path("status").asText("pending"),
                created.path("courier").path("name").asText(null),
                created.path("courier").path("phone_number").asText(null),
                created.path("tracking_url").asText(null)
        );
    }

    @Override
    public void cancel(String providerDeliveryId) {
        if (!configured() || providerDeliveryId == null || providerDeliveryId.isBlank()) {
            return;
        }
        post(customerPath("deliveries/" + encode(providerDeliveryId) + "/cancel"), token(), json.createObjectNode(), providerDeliveryId);
    }

    @Override
    public Optional<CourierUpdate> parseWebhook(String rawBody, String signature) {
        if (!UberWebhookParser.signatureMatches(rawBody, signature, credentials.webhookSigningKey())) {
            throw new CourierProviderException("Uber webhook signature rejected");
        }
        return UberWebhookParser.parse(rawBody);
    }

    private JsonNode post(String path, String token, ObjectNode body, String idempotencyKey) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(path))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", idempotencyKey)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new CourierProviderException("Uber Direct HTTP " + response.statusCode());
            }
            if (response.body() == null || response.body().isBlank()) {
                return json.createObjectNode();
            }
            return json.readTree(response.body());
        } catch (CourierProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new CourierProviderException("Uber Direct call failed");
        }
    }

    private String customerPath(String suffix) {
        return API + encode(credentials.customerId()) + "/" + suffix;
    }

    private synchronized String token() {
        if (accessToken != null && Instant.now().isBefore(accessTokenExpiry)) {
            return accessToken;
        }
        String form = "client_id=" + encode(credentials.clientId())
                + "&client_secret=" + encode(credentials.clientSecret())
                + "&grant_type=client_credentials"
                + "&scope=" + encode("eats.deliveries");
        try {
            HttpRequest request = HttpRequest.newBuilder(TOKEN_URI)
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new CourierProviderException("Uber Direct auth HTTP " + response.statusCode());
            }
            JsonNode body = json.readTree(response.body());
            accessToken = body.path("access_token").asText(null);
            if (accessToken == null || accessToken.isBlank()) {
                throw new CourierProviderException("Uber Direct auth returned no token");
            }
            long seconds = body.path("expires_in").asLong(3600);
            accessTokenExpiry = Instant.now().plusSeconds(Math.max(30, seconds - 60));
            return accessToken;
        } catch (CourierProviderException e) {
            throw e;
        } catch (Exception e) {
            throw new CourierProviderException("Uber Direct auth failed");
        }
    }

    private String addressJson(String street, String unit, String city, String state, String zip, String country) {
        try {
            ObjectNode address = json.createObjectNode();
            ArrayNode lines = address.putArray("street_address");
            lines.add(street == null ? "" : street);
            if (unit != null && !unit.isBlank()) {
                lines.add(unit);
            }
            address.put("city", blankTo(city, ""));
            address.put("state", blankTo(state, ""));
            address.put("zip_code", blankTo(zip, ""));
            address.put("country", blankTo(country, "CA"));
            return json.writeValueAsString(address);
        } catch (Exception e) {
            throw new CourierProviderException("Uber Direct address failed");
        }
    }

    static String e164(String phone) {
        if (phone == null || phone.isBlank()) {
            throw new CourierProviderException("Uber Direct requires a phone number");
        }
        String trimmed = phone.trim();
        if (trimmed.startsWith("+")) {
            return trimmed;
        }
        String digits = trimmed.replaceAll("\\D", "");
        if (digits.length() == 10) {
            return "+1" + digits;
        }
        if (digits.length() == 11 && digits.startsWith("1")) {
            return "+" + digits;
        }
        throw new CourierProviderException("Uber Direct phone is not E.164");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
