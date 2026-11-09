package com.umameats.fulfillment;

import java.util.List;

public record CreateDeliveryRequest(
        String orderId,
        String pickupName,
        String pickupPhone,
        String pickupStreet,
        String pickupCity,
        String pickupState,
        String pickupZip,
        String pickupCountry,
        Double pickupLat,
        Double pickupLng,
        String dropoffName,
        String dropoffPhone,
        String dropoffStreet,
        String dropoffUnit,
        String dropoffCity,
        String dropoffState,
        String dropoffZip,
        String dropoffCountry,
        Double dropoffLat,
        Double dropoffLng,
        String dropoffNotes,
        String pin,
        Long tipCents,
        List<Item> items
) {
    public record Item(String name, int quantity) {
    }
}
