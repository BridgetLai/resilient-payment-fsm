package com.resilientpay.payment.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.resilientpay.payment.persistence.entity.OutboxEventEntity;
import com.resilientpay.payment.persistence.repository.OutboxEventRepository;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskExecutor;

/** Verifies that the production after-commit channel runs off the request thread. */
class AfterCommitDispatcherTest {

    @Test
    void asyncDispatchSchedulesTheAttemptAndReturnsImmediately() {
        // Given
        OutboxEventRepository outbox = mock(OutboxEventRepository.class);
        OutboxTaskDeliverer sweeper = mock(OutboxTaskDeliverer.class);
        OutboxEventEntity row = pendingRow();
        when(outbox.findById(5L)).thenReturn(Optional.of(row));
        AtomicReference<Runnable> captured = new AtomicReference<>();
        TaskExecutor executor = captured::set;
        AfterCommitDispatcher dispatcher =
                new AfterCommitDispatcher(outbox, sweeper, executor, true);

        // When
        dispatcher.dispatchAfterCommitAsync(5L);

        // Then
        verifyNoInteractions(sweeper);
        assertThat(captured.get()).isNotNull();
        captured.get().run();
        verify(sweeper).deliverOnce(row);
    }

    @Test
    void asyncDisabledRunsTheAttemptSynchronously() {
        // Given
        OutboxEventRepository outbox = mock(OutboxEventRepository.class);
        OutboxTaskDeliverer sweeper = mock(OutboxTaskDeliverer.class);
        OutboxEventEntity row = pendingRow();
        when(outbox.findById(6L)).thenReturn(Optional.of(row));
        AfterCommitDispatcher dispatcher =
                new AfterCommitDispatcher(outbox, sweeper, Runnable::run, false);

        // When
        dispatcher.dispatchAfterCommitAsync(6L);

        // Then
        verify(sweeper).deliverOnce(row);
    }

    private static OutboxEventEntity pendingRow() {
        OutboxEventEntity row = new OutboxEventEntity();
        row.setStatus("PENDING");
        return row;
    }
}
