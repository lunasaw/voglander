#!/bin/bash
set -e

echo "=== PostgreSQL 迁移验证 ==="

run_dir=$(mktemp -d)
cid_file="$run_dir/container.id"
cleanup() {
    local cid
    if [[ -s "$cid_file" ]]; then
        cid=$(cat "$cid_file")
        if [[ ! "$cid" =~ ^[0-9a-f]{64}$ ]]; then
            echo "Invalid Docker container ID" >&2
            return 1
        fi
        docker rm -fv "$cid" >/dev/null || return 1
        rm "$cid_file"
    fi
    rmdir "$run_dir"
}
trap 'cleanup || exit 1' EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

POSTGRES_PASSWORD=$(openssl rand -hex 24)
export POSTGRES_PASSWORD
docker run -d --cidfile "$cid_file" --network none \
    -e POSTGRES_PASSWORD -e POSTGRES_DB=voglander_test postgres:16 >/dev/null
unset POSTGRES_PASSWORD
container_id=$(cat "$cid_file")

echo "等待 PostgreSQL 启动..."
for i in {1..30}; do
    if docker exec "$container_id" pg_isready -U postgres 2>/dev/null; then
        echo "PostgreSQL 已就绪"
        break
    fi
    if [ $i -eq 30 ]; then
        echo "错误: PostgreSQL 启动超时"
        docker logs "$container_id"
        exit 1
    fi
    sleep 2
done

echo ""
echo "=== 执行迁移脚本 ==="
docker exec -i "$container_id" psql -v ON_ERROR_STOP=1 -U postgres -d voglander_test < sql/migration/postgresql/1.0.28-cascade-attempt-fence.sql

echo ""
echo "=== 验证表结构 ==="
docker exec "$container_id" psql -v ON_ERROR_STOP=1 -U postgres -d voglander_test -c "\d tb_cascade_attempt_fence"

echo ""
echo "=== 验证索引 ==="
docker exec "$container_id" psql -v ON_ERROR_STOP=1 -U postgres -d voglander_test -c "
SELECT
    indexname,
    indexdef
FROM pg_indexes
WHERE schemaname = 'public'
    AND tablename = 'tb_cascade_attempt_fence';
"

echo ""
echo "=== 测试插入数据 ==="
docker exec "$container_id" psql -v ON_ERROR_STOP=1 -U postgres -d voglander_test -c "
INSERT INTO tb_cascade_attempt_fence
    (attempt_id, leg, site_id, peer_id, owner_epoch, node_id, node_epoch, media_vhost, media_app, stream_id, lease_id, revision)
VALUES
    ('550e8400-e29b-41d4-a716-446655440001', 'LOWER', 'siteB', 'siteA', '550e8400-e29b-41d4-a716-446655440002',
     'nodeB', 'epochB', 'vh', 'proxy', 'streamB', 'lease-001', 0);
SELECT * FROM tb_cascade_attempt_fence;
"

echo ""
echo "=== 测试唯一约束 ==="
if docker exec "$container_id" psql -v ON_ERROR_STOP=1 -U postgres -d voglander_test -c "
INSERT INTO tb_cascade_attempt_fence
    (attempt_id, leg, site_id, peer_id, owner_epoch, node_id, node_epoch, media_vhost, media_app, stream_id, lease_id, revision)
VALUES
    ('550e8400-e29b-41d4-a716-446655440003', 'LOWER', 'siteB', 'siteA', '550e8400-e29b-41d4-a716-446655440004',
     'nodeB', 'epochB', 'vh', 'proxy', 'streamB', 'lease-002', 0);
" 2>&1 | grep -q "duplicate key"; then
    echo "✓ 唯一约束正常工作（拒绝重复 stream_id）"
else
    echo "✗ 唯一约束未生效"
    exit 1
fi

echo ""
echo "=== 测试重复执行（幂等性）==="
docker exec -i "$container_id" psql -v ON_ERROR_STOP=1 -U postgres -d voglander_test < sql/migration/postgresql/1.0.28-cascade-attempt-fence.sql
echo "✓ 重复执行成功（CREATE TABLE IF NOT EXISTS 生效）"

echo ""
echo "=== 测试 128 字符边界 ==="
docker exec "$container_id" psql -v ON_ERROR_STOP=1 -U postgres -d voglander_test -c "
INSERT INTO tb_cascade_attempt_fence
    (attempt_id, leg, site_id, peer_id, owner_epoch, node_id, node_epoch, media_vhost, media_app, stream_id, lease_id, revision)
VALUES
    ('550e8400-e29b-41d4-a716-446655440005', 'LOWER', 'siteC', 'siteA', '550e8400-e29b-41d4-a716-446655440006',
     'nodeC', 'epochC', 'vh', 'app',
     '12345678901234567890123456789012345678901234567890123456789012345678901234567890123456789012345678901234567890123456789012345678',
     'lease-003', 0);
"
echo "✓ 128 字符长度插入成功"

echo ""
echo "=== PostgreSQL 验证通过 ✓ ==="
