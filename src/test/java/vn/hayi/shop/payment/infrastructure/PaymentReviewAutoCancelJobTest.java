package vn.hayi.shop.payment.infrastructure;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import vn.hayi.shop.payment.application.PaymentReviewAutoCancelService;
import vn.hayi.shop.platform.jobs.Jobs;

/** The scheduled auto-cancel runs only under its lock {@value PaymentReviewAutoCancelJob#LOCK} (BE #165). */
class PaymentReviewAutoCancelJobTest {

	@Test
	void theJobRunsTheServiceUnderItsOwnLock() {
		PaymentReviewAutoCancelService service = mock(PaymentReviewAutoCancelService.class);
		Jobs jobs = mock(Jobs.class);
		ArgumentCaptor<Runnable> job = ArgumentCaptor.forClass(Runnable.class);

		new PaymentReviewAutoCancelJob(service, jobs).run();

		verify(jobs).run(eq("payment-review-auto-cancel"), eq(PaymentReviewAutoCancelJob.LOCK_AT_MOST_FOR),
				job.capture());
		verify(service, never()).run();
		job.getValue().run();
		verify(service).run();
	}

	@Test
	void anotherInstanceHoldingTheLockMeansNoRun() {
		PaymentReviewAutoCancelService service = mock(PaymentReviewAutoCancelService.class);
		Jobs jobs = mock(Jobs.class);
		when(jobs.run(any(), any(), any())).thenReturn(false);

		new PaymentReviewAutoCancelJob(service, jobs).run();

		verify(service, never()).run();
	}

}
