package com.resilientpay.payment.gateway;

/**
 * Raised when a gateway call does not finish inside its channel's call timeout.
 *
 * <p>The router normalises this into the gateway contract: an unreachable observation, a retryable
 * close or refund result, or an unavailable initiation. It never reaches a caller as-is.
 */
public class ChannelTimeoutException extends RuntimeException {

    private final String channel;

    /**
     * Creates the exception for one channel.
     *
     * @param channel channel whose call timed out
     */
    public ChannelTimeoutException(String channel) {
        super("Gateway call on channel " + channel + " timed out");
        this.channel = channel;
    }

    /**
     * Returns the channel whose call timed out.
     *
     * @return channel code
     */
    public String channel() {
        return channel;
    }
}
