package com.resilientpay.payment;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Entry point of the resilient payment and order state machine engine.
 */
@SpringBootApplication
public class PaymentFsmApplication {

    public static void main(String[] args) {
        SpringApplication.run(PaymentFsmApplication.class, args);
    }
}
