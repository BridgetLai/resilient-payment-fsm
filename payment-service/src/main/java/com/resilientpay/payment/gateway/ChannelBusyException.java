package com.resilientpay.payment.gateway;

/**
 * Raised when a channel's bounded pool and queue are full and the new call is rejected.
 *
 * <p>Rejection is deliberate: running the work on the caller's thread would let one slow channel
 * occupy web or scheduler threads. The router normalises it like a timeout.
 */
public class ChannelBusyException extends RuntimeException {

    private final String channel;

    /**
     * Creates the exception for one channel.
     *
     * @param channel channel whose pool rejected the call
     * @param cause rejection raised by the executor
     */
    public ChannelBusyException(String channel, Throwable cause) {
        super("Channel " + channel + " is saturated; the call was rejected", cause);
        this.channel = channel;
    }

    /**
     * Returns the saturated channel.
     *
     * @return channel code
     */
    public String channel() {
        return channel;
    }
}
