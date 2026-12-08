package com.resilientpay.payment.webhook;

/** Raised when a webhook path names a channel that has no adapter. */
public class UnknownWebhookChannelException extends RuntimeException {

    public UnknownWebhookChannelException(String channel) {
        super("Unknown webhook channel: " + channel);
    }
}
