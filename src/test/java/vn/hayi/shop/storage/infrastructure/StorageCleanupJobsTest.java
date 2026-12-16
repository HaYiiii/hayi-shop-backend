package vn.hayi.shop.storage.infrastructure;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import vn.hayi.shop.platform.jobs.Jobs;
import vn.hayi.shop.storage.application.StorageCleanup;

/** Each Storage cleanup job runs only under its own lock (BE #166). */
class StorageCleanupJobsTest {

	@Test
	void eachJobRunsUnderItsOwnLock() {
		StorageCleanup cleanup = mock(StorageCleanup.class);
		when(cleanup.cleanOrphans()).thenReturn(new StorageCleanup.Result(0, 0, 0));
		when(cleanup.purgeArchived()).thenReturn(new StorageCleanup.Result(0, 0, 0));
		Jobs jobs = mock(Jobs.class);
		ArgumentCaptor<Runnable> job = ArgumentCaptor.forClass(Runnable.class);
		StorageCleanupJobs scheduled = new StorageCleanupJobs(cleanup, jobs);

		scheduled.orphans();
		verify(jobs).run(eq("orphan-file-cleanup"), eq(StorageCleanupJobs.LOCK_AT_MOST_FOR), job.capture());
		verify(cleanup, never()).cleanOrphans();
		job.getValue().run();
		verify(cleanup).cleanOrphans();

		scheduled.archived();
		verify(jobs).run(eq("storage-deletion-cleanup"), eq(StorageCleanupJobs.LOCK_AT_MOST_FOR), job.capture());
		job.getValue().run();
		verify(cleanup).purgeArchived();
	}

	@Test
	void anotherInstanceHoldingTheLockMeansNoRun() {
		StorageCleanup cleanup = mock(StorageCleanup.class);
		Jobs jobs = mock(Jobs.class);
		when(jobs.run(any(), any(), any())).thenReturn(false);

		new StorageCleanupJobs(cleanup, jobs).orphans();
		new StorageCleanupJobs(cleanup, jobs).archived();

		verify(cleanup, never()).cleanOrphans();
		verify(cleanup, never()).purgeArchived();
	}

}
