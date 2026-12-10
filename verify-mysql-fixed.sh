#!/bin/bash
set -e

echo "=== MySQL 8.0 迁移验证 ==="

# 清理旧容器
docker stop mysql-cascade-test 2>/dev/null || true
docker rm mysql-cascade-test 2>/dev/null || true

echo "启动 MySQL 8.0 测试容器..."
docker run -d \
    --name mysql-cascade-test \
    -e MYSQL_ROOT_PASSWORD=testpass \
    -e MYSQL_DATABASE=voglander_test \
    -p 33061:3306 \
    docker.m.daocloud.io/library/mysql:8.0 \
    --character-set-server=utf8mb4 \
    --collation-server=utf8mb4_bin

echo "等待 MySQL 完全启动（60秒）..."
sleep 60

echo ""
echo "=== 执行迁移脚本 ==="
docker exec -i mysql-cascade-test mysql -uroot -ptestpass voglander_test < sql/migration/mysql/1.0.28-cascade-attempt-fence.sql

echo ""
echo "=== 验证表已创建 ==="
docker exec mysql-cascade-test mysql -uroot -ptestpass voglander_test -e "SHOW TABLES;" | grep cascade

echo ""
echo "=== 验证 stream_id 字段长度 ==="
docker exec mysql-cascade-test mysql -uroot -ptestpass voglander_test -e "
SELECT
    COLUMN_NAME,
    COLUMN_TYPE,
    CHARACTER_MAXIMUM_LENGTH
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA='voglander_test'
    AND TABLE_NAME='tb_cascade_attempt_fence'
    AND COLUMN_NAME='stream_id';
"

echo ""
echo "=== 验证复合唯一索引 ==="
docker exec mysql-cascade-test mysql -uroot -ptestpass voglander_test -e "
SHOW INDEX FROM tb_cascade_attempt_fence WHERE Key_name LIKE 'site_id%';
"

echo ""
echo "=== 计算索引字节长度 ==="
docker exec mysql-cascade-test mysql -uroot -ptestpass voglander_test -e "
SELECT
    'site_id+node_id+node_epoch+media_vhost+media_app+stream_id' AS index_columns,
    (128+128+128+128+128+128) AS total_chars,
    (128+128+128+128+128+128)*4 AS bytes_utf8mb4,
    3072 AS mysql_limit,
    CASE
        WHEN (128+128+128+128+128+128)*4 <= 3072 THEN 'PASS'
        ELSE 'FAIL'
    END AS status;
"

echo ""
echo "=== 测试插入最大长度 stream_id ==="
docker exec mysql-cascade-test mysql -uroot -ptestpass voglander_test -e "
INSERT INTO tb_cascade_attempt_fence
    (attempt_id, leg, site_id, peer_id, owner_epoch, node_id, node_epoch, media_vhost, media_app, stream_id, lease_id, revision)
VALUES
    ('550e8400-e29b-41d4-a716-446655440001', 'LOWER', 'siteB', 'siteA', '550e8400-e29b-41d4-a716-446655440002',
     'nodeB', 'epochB', 'vh', 'proxy',
     REPEAT('x', 128),
     'lease-001', 0);
SELECT LENGTH(stream_id) as stream_id_length FROM tb_cascade_attempt_fence;
"

echo ""
echo "=== 测试唯一约束 ==="
if docker exec mysql-cascade-test mysql -uroot -ptestpass voglander_test -e "
INSERT INTO tb_cascade_attempt_fence
    (attempt_id, leg, site_id, peer_id, owner_epoch, node_id, node_epoch, media_vhost, media_app, stream_id, lease_id, revision)
VALUES
    ('550e8400-e29b-41d4-a716-446655440003', 'LOWER', 'siteB', 'siteA', '550e8400-e29b-41d4-a716-446655440004',
     'nodeB', 'epochB', 'vh', 'proxy',
     REPEAT('x', 128),
     'lease-002', 0);
" 2>&1 | grep -q "Duplicate entry"; then
    echo "✓ 唯一约束正常工作"
else
    echo "✗ 唯一约束未生效"
    exit 1
fi

echo ""
echo "=== 测试幂等性（重复执行）==="
docker exec -i mysql-cascade-test mysql -uroot -ptestpass voglander_test < sql/migration/mysql/1.0.28-cascade-attempt-fence.sql
echo "✓ 重复执行成功"

echo ""
echo "=== 验证 tb_cascade_peer_offer 表 ==="
docker exec mysql-cascade-test mysql -uroot -ptestpass voglander_test -e "
INSERT INTO tb_cascade_peer_offer
    (attempt_id, local_site, peer_site, peer_role, peer_owner_epoch)
VALUES
    ('550e8400-e29b-41d4-a716-446655440005', 'siteA', 'siteB', 'LOWER', '550e8400-e29b-41d4-a716-446655440006');
SELECT * FROM tb_cascade_peer_offer;
"

echo ""
echo "=== 清理 ==="
docker stop mysql-cascade-test >/dev/null
docker rm mysql-cascade-test >/dev/null

echo ""
echo "=== MySQL 8.0 验证通过 ✓ ==="
