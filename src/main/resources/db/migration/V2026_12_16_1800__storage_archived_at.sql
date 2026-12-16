-- BE #182 (ERD 16): when an object was archived, so the Storage Deletion Cleanup grace period is counted from it and
-- not from updated_at. Existing ARCHIVED rows were not changed after archive(), so updated_at is their archive time.
ALTER TABLE sto_stored_object
  ADD COLUMN archived_at DATETIME(6) NULL AFTER finalized_at,
  ADD KEY ix_sto_stored_object__status_archived (status, archived_at);

UPDATE sto_stored_object SET archived_at = updated_at WHERE status = 'ARCHIVED';
