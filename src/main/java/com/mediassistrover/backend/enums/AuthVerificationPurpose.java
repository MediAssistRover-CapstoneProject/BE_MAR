package com.mediassistrover.backend.enums;
public enum AuthVerificationPurpose {
    DELIVERY_SENDER, DELIVERY_RECEIVER, DELIVERY_SOS;

    public String permission() {
        return switch (this) {
            case DELIVERY_SENDER -> "DELIVERY_SEND";
            case DELIVERY_RECEIVER -> "DELIVERY_RECEIVE";
            case DELIVERY_SOS -> "DELIVERY_RECOVER";
        };
    }
}
