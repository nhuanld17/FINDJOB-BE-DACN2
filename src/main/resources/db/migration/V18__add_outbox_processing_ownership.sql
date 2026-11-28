-- Hai cột này tạo "quyền sở hữu có thời hạn" cho một lần xử lý.
-- Row PENDING/QUEUED chưa có owner nên cả hai cột đều NULL.
-- Khi consumer claim row, nó ghi một UUID riêng và thời điểm lease hết hạn.
ALTER TABLE outbox
    ADD COLUMN processing_token UUID,
    ADD COLUMN lease_until TIMESTAMPTZ;

-- Reclaimer chỉ cần quét lease của các row đang PROCESSING, nên dùng partial index
-- để index nhỏ hơn và không chứa các row terminal như SENT/FAILED.
CREATE INDEX idx_outbox_processing_lease
    ON outbox (lease_until)
    WHERE status = 'PROCESSING';

-- Hỗ trợ tìm các row QUEUED bị kẹt lâu mà chưa được consumer claim.
CREATE INDEX idx_outbox_queued_updated
    ON outbox (updated_at)
    WHERE status = 'QUEUED';
