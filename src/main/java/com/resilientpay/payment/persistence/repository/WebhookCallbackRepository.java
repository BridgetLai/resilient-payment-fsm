package com.resilientpay.payment.persistence.repository;

import com.resilientpay.payment.persistence.entity.WebhookCallbackEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** Read access to received webhook callbacks. */
public interface WebhookCallbackRepository extends JpaRepository<WebhookCallbackEntity, Long> {

    Optional<WebhookCallbackEntity> findByCallbackId(String callbackId);

    List<WebhookCallbackEntity> findByProcessingOutcome(String processingOutcome);
}
