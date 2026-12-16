package vn.hayi.shop.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import vn.hayi.shop.payment.application.PaymentExpiryService;
import vn.hayi.shop.platform.jobs.Jobs;

/**
 * The scheduled Payment Expiry runs the service only under its lock {@value PaymentExpiryJob#LOCK} (BE #164); what a
 * lock held by another instance does is in {@code JobsTest}.
 */
class PaymentExpiryJobTest {

	@Test
	void theJobRunsTheServiceUnderItsOwnLock() {
		PaymentExpiryService service = mock(PaymentExpiryService.class);
		when(service.run()).thenReturn(new PaymentExpiryService.Result(0, 0));
		Jobs jobs = mock(Jobs.class);
		ArgumentCaptor<Runnable> job = ArgumentCaptor.forClass(Runnable.class);

		new PaymentExpiryJob(service, jobs).run();

		verify(jobs).run(eq("payment-expiry"), eq(PaymentExpiryJob.LOCK_AT_MOST_FOR), job.capture());
		verify(service, never()).run();
		job.getValue().run();
		verify(service).run();
		assertThat(PaymentExpiryJob.LOCK_AT_MOST_FOR).isPositive();
	}

	@Test
	void anotherInstanceHoldingTheLockMeansNoRun() {
		PaymentExpiryService service = mock(PaymentExpiryService.class);
		Jobs jobs = mock(Jobs.class);
		when(jobs.run(any(), any(), any())).thenReturn(false);

		new PaymentExpiryJob(service, jobs).run();

		verify(service, never()).run();
	}

}
