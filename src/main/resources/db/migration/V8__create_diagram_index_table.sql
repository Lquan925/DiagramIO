-- V8: Triển khai mẫu thiết kế Index Table (diagram_index) tách riêng metadata tra cứu mỏng
-- khỏi bảng chính diagrams (chứa cột JSONB data nặng tới 2 MB/dòng).
-- Nhánh đọc CQRS (liet ke / lọc loại / tìm tên / phân trang offset & cursor) đọc hoàn toàn trên diagram_index,
-- chỉ khi xem chi tiết 1 sơ đồ mới trỏ khóa chính id sang bảng gốc diagrams.

CREATE TABLE diagram_index (
    id UUID PRIMARY KEY REFERENCES diagrams(id) ON DELETE CASCADE,
    title VARCHAR(255) NOT NULL,
    diagram_type VARCHAR(20) NOT NULL CHECK (diagram_type IN ('UML', 'ERD')),
    version INT NOT NULL DEFAULT 1,
    is_public BOOLEAN NOT NULL DEFAULT FALSE,
    owner_id UUID NOT NULL,
    updated_by UUID,
    created_at TIMESTAMP WITH TIME ZONE,
    updated_at TIMESTAMP WITH TIME ZONE
);

-- Đồng bộ dữ liệu sẵn có từ bảng gốc diagrams sang bảng chỉ mục diagram_index
INSERT INTO diagram_index (
    id, title, diagram_type, version, is_public, owner_id, updated_by, created_at, updated_at
)
SELECT id, title, diagram_type, version, is_public, owner_id, updated_by, created_at, updated_at
FROM diagrams
ON CONFLICT (id) DO UPDATE SET
    title = EXCLUDED.title,
    diagram_type = EXCLUDED.diagram_type,
    version = EXCLUDED.version,
    is_public = EXCLUDED.is_public,
    owner_id = EXCLUDED.owner_id,
    updated_by = EXCLUDED.updated_by,
    created_at = EXCLUDED.created_at,
    updated_at = EXCLUDED.updated_at;

-- Các chỉ mục tra cứu bao phủ (Covering Indexes với INCLUDE) phục vụ Index-Only Scan trên bảng mỏng diagram_index:
-- 1. Tra cứu danh sách sơ đồ theo chủ sở hữu, sắp xếp mới nhất trước
CREATE INDEX idx_diagram_index_owner_updated_id
    ON diagram_index (owner_id, updated_at DESC, id DESC)
    INCLUDE (title, diagram_type, version, is_public, updated_by, created_at);

-- 2. Tra cứu danh sách sơ đồ theo chủ sở hữu + lọc loại (UML / ERD)
CREATE INDEX idx_diagram_index_owner_type_updated_id
    ON diagram_index (owner_id, diagram_type, updated_at DESC, id DESC)
    INCLUDE (title, version, is_public, updated_by, created_at);

-- 3. Partial covering index chỉ đánh chỉ mục cho sơ đồ công khai (is_public = TRUE)
CREATE INDEX idx_diagram_index_public_updated_id
    ON diagram_index (updated_at DESC, id DESC)
    INCLUDE (title, diagram_type, version, is_public, owner_id, updated_by, created_at)
    WHERE is_public = TRUE;

-- 4. GIN trigram index phục vụ tìm kiếm chuỗi con không phân biệt hoa thường trên tên sơ đồ
CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;

CREATE INDEX idx_diagram_index_title_upper_trgm
    ON diagram_index USING gin (UPPER(title) public.gin_trgm_ops);

-- Hàm trigger giữ bảng chỉ mục diagram_index luôn đồng bộ nguyên tử (cùng transaction) với bảng gốc diagrams.
-- Dùng TG_TABLE_SCHEMA để hoạt động chính xác trên cả schema public lẫn các schema tách biệt trong kiểm thử.
CREATE OR REPLACE FUNCTION sync_diagram_index()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        EXECUTE format('DELETE FROM %I.diagram_index WHERE id = $1', TG_TABLE_SCHEMA)
            USING OLD.id;
        RETURN OLD;
    END IF;

    IF TG_OP = 'UPDATE' AND OLD.id IS DISTINCT FROM NEW.id THEN
        EXECUTE format('DELETE FROM %I.diagram_index WHERE id = $1', TG_TABLE_SCHEMA)
            USING OLD.id;
    END IF;

    EXECUTE format(
        'INSERT INTO %I.diagram_index (
             id, title, diagram_type, version, is_public, owner_id, updated_by, created_at, updated_at
         ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)
         ON CONFLICT (id) DO UPDATE SET
             title = EXCLUDED.title,
             diagram_type = EXCLUDED.diagram_type,
             version = EXCLUDED.version,
             is_public = EXCLUDED.is_public,
             owner_id = EXCLUDED.owner_id,
             updated_by = EXCLUDED.updated_by,
             created_at = EXCLUDED.created_at,
             updated_at = EXCLUDED.updated_at',
        TG_TABLE_SCHEMA
    ) USING
        NEW.id,
        NEW.title,
        NEW.diagram_type,
        NEW.version,
        NEW.is_public,
        NEW.owner_id,
        NEW.updated_by,
        NEW.created_at,
        NEW.updated_at;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_diagrams_sync_index_ins_del
    AFTER INSERT OR DELETE ON diagrams
    FOR EACH ROW
    EXECUTE FUNCTION sync_diagram_index();

-- Chỉ kích hoạt cập nhật bảng chỉ mục khi các cột metadata thực sự thay đổi;
-- nếu chỉ cập nhật nội dung JSONB data mà metadata giữ nguyên thì bỏ qua để tránh ghi thừa.
CREATE TRIGGER trg_diagrams_sync_index_upd
    AFTER UPDATE OF id, title, diagram_type, version, is_public, owner_id, updated_by, created_at, updated_at
    ON diagrams
    FOR EACH ROW
    WHEN (
        OLD.id IS DISTINCT FROM NEW.id
        OR OLD.title IS DISTINCT FROM NEW.title
        OR OLD.diagram_type IS DISTINCT FROM NEW.diagram_type
        OR OLD.version IS DISTINCT FROM NEW.version
        OR OLD.is_public IS DISTINCT FROM NEW.is_public
        OR OLD.owner_id IS DISTINCT FROM NEW.owner_id
        OR OLD.updated_by IS DISTINCT FROM NEW.updated_by
        OR OLD.created_at IS DISTINCT FROM NEW.created_at
        OR OLD.updated_at IS DISTINCT FROM NEW.updated_at
    )
    EXECUTE FUNCTION sync_diagram_index();
