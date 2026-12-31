-- Shop expense ledger permissions, OWNER and ADMIN only (API 01-security §7.6, Decision BO6).

INSERT INTO iam_permission (id, code, description, created_at) VALUES
  (UUID_TO_BIN('01a14967-f932-7a10-8c11-3f0b6d2e9a41'), 'EXPENSE_VIEW', 'Xem Sổ chi', UTC_TIMESTAMP(6)),
  (UUID_TO_BIN('01a14967-f933-7b22-9d52-61c4a8f07b3e'), 'EXPENSE_MANAGE', 'Tạo, sửa, huỷ khoản chi', UTC_TIMESTAMP(6));

INSERT INTO iam_role_permission (role_id, permission_id)
SELECT r.id, p.id FROM iam_role r JOIN iam_permission p ON p.code IN ('EXPENSE_VIEW', 'EXPENSE_MANAGE')
WHERE r.code IN ('OWNER', 'ADMIN');
