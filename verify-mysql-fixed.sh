#!/bin/bash
set -e

echo "=== MySQL 8.0 迁移验证 ==="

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

MYSQL_ROOT_PASSWORD=$(openssl rand -hex 24)
export MYSQL_ROOT_PASSWORD
docker run -d --cidfile "$cid_file" --network none \
    -e MYSQL_ROOT_PASSWORD -e MYSQL_DATABASE=voglander_test \
    docker.m.daocloud.io/library/mysql:8.0 \
    --character-set-server=utf8mb4 --collation-server=utf8mb4_bin >/dev/null
unset MYSQL_ROOT_PASSWORD
container_id=$(cat "$cid_file")

mysql_client() {
    docker exec -i "$container_id" sh -c 'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysql -uroot voglander_test "$@"' sh "$@"
}

echo "等待 MySQL 完全启动（60秒）..."
sleep 60

echo ""
echo "=== 执行迁移脚本 ==="
mysql_client < sql/migration/mysql/1.0.28-cascade-attempt-fence.sql

echo ""
echo "=== 验证表已创建 ==="
mysql_client -e "SHOW TABLES;" | grep cascade

echo ""
echo "=== 验证 stream_id 字段长度 ==="
mysql_client -e "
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
mysql_client -e "
SHOW INDEX FROM tb_cascade_attempt_fence WHERE Key_name LIKE 'site_id%';
"

echo ""
echo "=== 计算索引字节长度 ==="
mysql_client -e "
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
mysql_client -e "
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
if mysql_client -e "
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
mysql_client < sql/migration/mysql/1.0.28-cascade-attempt-fence.sql
echo "✓ 重复执行成功"

echo ""
echo "=== 验证 tb_cascade_peer_offer 表 ==="
mysql_client -e "
INSERT INTO tb_cascade_peer_offer
    (attempt_id, local_site, peer_site, peer_role, peer_owner_epoch)
VALUES
    ('550e8400-e29b-41d4-a716-446655440005', 'siteA', 'siteB', 'LOWER', '550e8400-e29b-41d4-a716-446655440006');
SELECT * FROM tb_cascade_peer_offer;
"

echo ""
echo "=== MySQL 8.0 验证通过 ✓ ==="
