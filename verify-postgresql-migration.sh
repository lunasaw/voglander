#!/bin/bash
set -e

echo "=== PostgreSQL 迁移验证 ==="

# 检查是否有运行的 PostgreSQL 容器
if docker ps --format '{{.Names}}' | grep -q "^pg-cascade-test$"; then
    echo "停止现有测试容器..."
    docker stop pg-cascade-test >/dev/null 2>&1 || true
    docker rm pg-cascade-test >/dev/null 2>&1 || true
fi

echo "启动 PostgreSQL 测试容器..."
docker run -d \
    --name pg-cascade-test \
    -e POSTGRES_PASSWORD=testpass \
    -e POSTGRES_DB=voglander_test \
    -p 54321:5432 \
    postgres:16

echo "等待 PostgreSQL 启动..."
for i in {1..30}; do
    if docker exec pg-cascade-test pg_isready -U postgres 2>/dev/null; then
        echo "PostgreSQL 已就绪"
        break
    fi
    if [ $i -eq 30 ]; then
        echo "错误: PostgreSQL 启动超时"
        docker logs pg-cascade-test
        exit 1
    fi
    sleep 2
done

echo ""
echo "=== 执行迁移脚本 ==="
docker exec -i pg-cascade-test psql -U postgres -d voglander_test < sql/migration/postgresql/1.0.28-cascade-attempt-fence.sql

echo ""
echo "=== 验证表结构 ==="
docker exec pg-cascade-test psql -U postgres -d voglander_test -c "\d tb_cascade_attempt_fence"

echo ""
echo "=== 验证索引 ==="
docker exec pg-cascade-test psql -U postgres -d voglander_test -c "
SELECT
    indexname,
    indexdef
FROM pg_indexes
WHERE schemaname = 'public'
    AND tablename = 'tb_cascade_attempt_fence';
"

echo ""
echo "=== 测试插入数据 ==="
docker exec pg-cascade-test psql -U postgres -d voglander_test -c "
INSERT INTO tb_cascade_attempt_fence
    (attempt_id, leg, site_id, peer_id, owner_epoch, node_id, node_epoch, media_vhost, media_app, stream_id, lease_id, revision)
VALUES
    ('550e8400-e29b-41d4-a716-446655440001', 'LOWER', 'siteB', 'siteA', '550e8400-e29b-41d4-a716-446655440002',
     'nodeB', 'epochB', 'vh', 'proxy', 'streamB', 'lease-001', 0);
SELECT * FROM tb_cascade_attempt_fence;
"

echo ""
echo "=== 测试唯一约束 ==="
if docker exec pg-cascade-test psql -U postgres -d voglander_test -c "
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
docker exec -i pg-cascade-test psql -U postgres -d voglander_test < sql/migration/postgresql/1.0.28-cascade-attempt-fence.sql
echo "✓ 重复执行成功（CREATE TABLE IF NOT EXISTS 生效）"

echo ""
echo "=== 测试 128 字符边界 ==="
docker exec pg-cascade-test psql -U postgres -d voglander_test -c "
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
echo "=== 清理 ==="
docker stop pg-cascade-test >/dev/null
docker rm pg-cascade-test >/dev/null

echo ""
echo "=== PostgreSQL 验证通过 ✓ ==="
