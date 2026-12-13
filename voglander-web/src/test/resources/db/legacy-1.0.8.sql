-- Pre-1.0.9 schema from 870b2b8eee248249c21e5dd05f1e7c34f6cd9db3, sql/voglander-sqlite.sql.
-- CREATE statements only. No users, passwords, or other seed data.

CREATE TABLE tb_device
(
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time    DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time    DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    device_id      VARCHAR(64)                            NOT NULL,
    type           INTEGER      DEFAULT 1                 NOT NULL,
    status         INTEGER      DEFAULT 0                 NOT NULL,
    name           VARCHAR(255) DEFAULT '',
    ip             VARCHAR(64)                            NOT NULL,
    port           INTEGER                                NOT NULL,
    register_time  DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    keepalive_time DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    server_ip      VARCHAR(255)                           NOT NULL,
    extend         TEXT
);

CREATE UNIQUE INDEX uk_device ON tb_device (device_id);

CREATE TABLE tb_device_channel
(
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    status      INTEGER      DEFAULT 0                 NOT NULL,
    channel_id      VARCHAR(50)  NOT NULL,
    device_id       VARCHAR(64)  NOT NULL,
    name            VARCHAR(255) DEFAULT NULL,
    last_seen_time  DATETIME     DEFAULT NULL,
    status_source   VARCHAR(32)  DEFAULT NULL,
    missing_count   INTEGER      NOT NULL DEFAULT 0,
    extend          TEXT
);

CREATE UNIQUE INDEX idx_channel_device ON tb_device_channel (channel_id, device_id);

CREATE INDEX idx_device_id ON tb_device_channel (device_id);

CREATE INDEX idx_device_status ON tb_device_channel (device_id, status);

CREATE TABLE tb_device_config
(
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time  DATETIME DEFAULT CURRENT_TIMESTAMP,
    update_time  DATETIME DEFAULT CURRENT_TIMESTAMP,
    device_id    INTEGER      NOT NULL,
    config_key   VARCHAR(64)  NOT NULL,
    config_value VARCHAR(255) NOT NULL,
    extend       TEXT
);

CREATE UNIQUE INDEX idx_device_config ON tb_device_config (device_id, config_key);

CREATE TABLE tb_export_task
(
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    gmt_create  DATETIME      DEFAULT CURRENT_TIMESTAMP NOT NULL,
    gmt_update  DATETIME      DEFAULT CURRENT_TIMESTAMP NOT NULL,
    biz_id      VARCHAR(255)                            NOT NULL,
    member_cnt  INTEGER       DEFAULT 0                 NOT NULL,
    format      VARCHAR(10)                             NOT NULL,
    apply_time  DATETIME      DEFAULT CURRENT_TIMESTAMP NOT NULL,
    export_time DATETIME      DEFAULT NULL,
    url         VARCHAR(2500) DEFAULT NULL,
    status      INTEGER       DEFAULT 0                 NOT NULL,
    deleted     INTEGER       DEFAULT 0                 NOT NULL,
    param       TEXT,
    name        VARCHAR(500)  DEFAULT NULL,
    type        INTEGER       DEFAULT 0                 NOT NULL,
    expired     INTEGER       DEFAULT 0                 NOT NULL,
    extend      TEXT,
    apply_user  VARCHAR(256)  DEFAULT NULL
);

CREATE INDEX idx_biz_id ON tb_export_task (biz_id);

CREATE TABLE sequence
(
    seq_name      VARCHAR(50) PRIMARY KEY NOT NULL,
    current_val   INTEGER                 NOT NULL,
    increment_val INTEGER DEFAULT 1       NOT NULL
);

CREATE TABLE tb_media_node
(
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time  DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time  DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    server_id    VARCHAR(64)                            NOT NULL,
    name         VARCHAR(255) DEFAULT '',
    host         VARCHAR(255)                           NOT NULL,
    secret       VARCHAR(255)                           NOT NULL,
    enabled      INTEGER      DEFAULT 1                 NOT NULL,
    hook_enabled INTEGER      DEFAULT 1                 NOT NULL,
    weight       INTEGER      DEFAULT 100               NOT NULL,
    keepalive    INTEGER      DEFAULT 0,
    status       INTEGER      DEFAULT 0                 NOT NULL,
    description  VARCHAR(500) DEFAULT '',
    extend       TEXT
);

CREATE UNIQUE INDEX uk_server_id ON tb_media_node (server_id);

CREATE TABLE tb_media_session
(
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time  DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time  DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    call_id      VARCHAR(255) NOT NULL,
    device_id    VARCHAR(64)  DEFAULT NULL,
    channel_id   VARCHAR(64)  DEFAULT NULL,
    ssrc         VARCHAR(32)  DEFAULT NULL,
    stream       VARCHAR(255) DEFAULT NULL,
    status       INTEGER      NOT NULL DEFAULT 2,
    session_type VARCHAR(32)  DEFAULT NULL,
    extend       TEXT,
    stream_id      VARCHAR(128) DEFAULT NULL,
    node_server_id VARCHAR(64)  DEFAULT NULL,
    ref_count      INTEGER      NOT NULL DEFAULT 0
);

CREATE UNIQUE INDEX uk_call_id ON tb_media_session (call_id);

CREATE UNIQUE INDEX uk_media_session_stream_id ON tb_media_session (stream_id);

CREATE INDEX idx_media_session_device_id ON tb_media_session (device_id);

CREATE INDEX idx_media_session_status ON tb_media_session (status);

CREATE INDEX idx_media_session_status_node ON tb_media_session (status, node_server_id);

CREATE INDEX idx_media_session_device_channel ON tb_media_session (device_id, channel_id, status);

CREATE TABLE tb_alarm
(
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time DATETIME    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    device_id   VARCHAR(64) NOT NULL,
    channel_id  VARCHAR(64) DEFAULT NULL,
    alarm_type  INTEGER     DEFAULT NULL,
    alarm_level INTEGER     DEFAULT NULL,
    alarm_time  DATETIME    DEFAULT NULL,
    description VARCHAR(512) DEFAULT NULL,
    ack_status  INTEGER     NOT NULL DEFAULT 0,
    extend      TEXT
);

CREATE INDEX idx_alarm_device_time ON tb_alarm (device_id, alarm_time);

CREATE INDEX idx_alarm_level_status ON tb_alarm (alarm_level, ack_status);

CREATE TABLE tb_dept
(
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time DATETIME DEFAULT CURRENT_TIMESTAMP NOT NULL,
    parent_id   INTEGER  DEFAULT 0,
    dept_name   VARCHAR(100)                       NOT NULL,
    dept_code   VARCHAR(50),
    remark      VARCHAR(500),
    status      INTEGER  DEFAULT 1,
    sort_order  INTEGER  DEFAULT 0,
    leader      VARCHAR(50),
    phone       VARCHAR(20),
    email       VARCHAR(100),
    extend      TEXT
);

CREATE INDEX idx_parent_id ON tb_dept (parent_id);

CREATE INDEX idx_dept_name ON tb_dept (dept_name);

CREATE INDEX idx_dept_status ON tb_dept (status);

CREATE TABLE tb_user
(
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    username    VARCHAR(64)                            NOT NULL,
    password    VARCHAR(255)                           NOT NULL,
    nickname    VARCHAR(255) DEFAULT '',
    email       VARCHAR(255) DEFAULT '',
    phone       VARCHAR(20)  DEFAULT '',
    avatar      VARCHAR(500) DEFAULT '',
    status      INTEGER      DEFAULT 1                 NOT NULL,
    last_login  DATETIME     DEFAULT NULL,
    extend      TEXT
);

CREATE UNIQUE INDEX uk_username ON tb_user (username);

CREATE TABLE tb_role
(
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    role_name   VARCHAR(255)                           NOT NULL,
    description VARCHAR(500) DEFAULT '',
    status      INTEGER      DEFAULT 1                 NOT NULL,
    extend      TEXT
);

CREATE TABLE tb_menu
(
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    parent_id   INTEGER      DEFAULT 0                 NOT NULL,
    menu_code   VARCHAR(64)                            NOT NULL,
    menu_name   VARCHAR(255)                           NOT NULL,
    menu_type   INTEGER      DEFAULT 1                 NOT NULL,
    path        VARCHAR(255) DEFAULT '',
    component   VARCHAR(255) DEFAULT '',
    icon        VARCHAR(255) DEFAULT '',
    sort_order  INTEGER      DEFAULT 0                 NOT NULL,
    status      INTEGER      DEFAULT 1                 NOT NULL,
    permission  VARCHAR(255) DEFAULT '',
    meta        TEXT, -- JSON stored as TEXT in SQLite
    extend      TEXT
);

CREATE UNIQUE INDEX uk_menu_code ON tb_menu (menu_code);

CREATE INDEX idx_menu_parent_id ON tb_menu (parent_id);

CREATE TABLE tb_user_role
(
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME DEFAULT CURRENT_TIMESTAMP NOT NULL,
    user_id     INTEGER                            NOT NULL,
    role_id     INTEGER                            NOT NULL
);

CREATE UNIQUE INDEX uk_user_role ON tb_user_role (user_id, role_id);

CREATE TABLE tb_role_menu
(
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time DATETIME DEFAULT CURRENT_TIMESTAMP NOT NULL,
    role_id     INTEGER                            NOT NULL,
    menu_id     INTEGER                            NOT NULL
);

CREATE UNIQUE INDEX uk_role_menu ON tb_role_menu (role_id, menu_id);

CREATE TABLE tb_stream_proxy
(
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time   DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time   DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    app           VARCHAR(255)                           NOT NULL,
    stream        VARCHAR(255)                           NOT NULL,
    url           VARCHAR(1000)                          NOT NULL,
    status        INTEGER      DEFAULT 1                 NOT NULL,
    online_status INTEGER      DEFAULT 0                 NOT NULL,
    proxy_key     VARCHAR(255) DEFAULT NULL,
    server_id     VARCHAR(64)  DEFAULT NULL,
    enabled       INTEGER      DEFAULT 1                 NOT NULL,
    description   VARCHAR(500) DEFAULT '',
    extend        TEXT
);

CREATE UNIQUE INDEX uk_app_stream ON tb_stream_proxy (app, stream);

CREATE INDEX idx_stream_proxy_key ON tb_stream_proxy (proxy_key);

CREATE INDEX idx_stream_proxy_status ON tb_stream_proxy (status);

CREATE INDEX idx_stream_proxy_online_status ON tb_stream_proxy (online_status);

CREATE INDEX idx_stream_proxy_server_id ON tb_stream_proxy (server_id);

CREATE TABLE tb_push_proxy
(
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time   DATETIME    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time   DATETIME    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    app           VARCHAR(255)                          NOT NULL,
    stream        VARCHAR(255)                          NOT NULL,
    dst_url       VARCHAR(1000)                         NOT NULL,
    schema        VARCHAR(50) DEFAULT 'rtmp'            NOT NULL,
    status        INTEGER     DEFAULT 1                 NOT NULL,
    online_status INTEGER     DEFAULT 0                 NOT NULL,
    proxy_key     VARCHAR(255) DEFAULT NULL,
    server_id     VARCHAR(64)  DEFAULT NULL,
    enabled       INTEGER     DEFAULT 1                 NOT NULL,
    description   VARCHAR(500) DEFAULT '',
    extend        TEXT -- 扩展字段，包含vhost、retryCount、rtpType、timeoutSec等ZLM特定参数
);

CREATE UNIQUE INDEX uk_push_app_stream ON tb_push_proxy (app, stream);

CREATE INDEX idx_push_proxy_key ON tb_push_proxy (proxy_key);

CREATE INDEX idx_push_proxy_status ON tb_push_proxy (status);

CREATE INDEX idx_push_proxy_online_status ON tb_push_proxy (online_status);

CREATE INDEX idx_push_proxy_server_id ON tb_push_proxy (server_id);

CREATE INDEX idx_push_proxy_schema ON tb_push_proxy (schema);

CREATE TABLE tb_cascade_platform
(
    id                 INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time        DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time        DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    platform_id        VARCHAR(64)                            NOT NULL,
    platform_ip        VARCHAR(64)                            NOT NULL,
    platform_port      INTEGER                                NOT NULL,
    platform_domain    VARCHAR(64)                            NOT NULL,
    username           VARCHAR(64)  DEFAULT ''                NOT NULL,
    password           VARCHAR(128) DEFAULT ''                NOT NULL,
    local_client_id    VARCHAR(64)                            NOT NULL,
    local_ip           VARCHAR(64)  DEFAULT NULL,
    local_port         INTEGER      DEFAULT 5070              NOT NULL,
    enabled            INTEGER      DEFAULT 1                 NOT NULL,
    register_status    INTEGER      DEFAULT 0                 NOT NULL,
    keepalive_interval INTEGER      DEFAULT 60                NOT NULL,
    register_expires   INTEGER      DEFAULT 3600              NOT NULL,
    charset            VARCHAR(10)  DEFAULT 'GB2312'          NOT NULL,
    transport          VARCHAR(10)  DEFAULT 'UDP'             NOT NULL,
    extend             TEXT
);

CREATE UNIQUE INDEX uk_cascade_platform_id ON tb_cascade_platform (platform_id);

CREATE TABLE tb_cascade_channel
(
    id                 INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time        DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time        DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    platform_id        VARCHAR(64)                            NOT NULL,
    local_device_id    VARCHAR(64)                            NOT NULL,
    local_channel_id   VARCHAR(64)                            NOT NULL,
    cascade_channel_id VARCHAR(64)                            NOT NULL,
    cascade_name       VARCHAR(255) DEFAULT NULL,
    enabled            INTEGER      DEFAULT 1                 NOT NULL
);

CREATE UNIQUE INDEX uk_cascade_platform_local ON tb_cascade_channel (platform_id, local_channel_id);

CREATE TABLE tb_cascade_subscribe
(
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time  DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time  DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    platform_id  VARCHAR(64)                            NOT NULL,
    sub_type     VARCHAR(32)                            NOT NULL,
    call_id      VARCHAR(255) DEFAULT NULL,
    sn           VARCHAR(64)  DEFAULT NULL,
    expires      INTEGER      DEFAULT 3600              NOT NULL,
    interval_sec INTEGER      DEFAULT NULL,
    expire_time  DATETIME     DEFAULT NULL,
    status       INTEGER      DEFAULT 1                 NOT NULL,
    extend       TEXT
);

CREATE UNIQUE INDEX uk_cascade_subscribe ON tb_cascade_subscribe (platform_id, sub_type);

CREATE INDEX idx_cascade_subscribe_expire ON tb_cascade_subscribe (status, expire_time);

CREATE TABLE tb_cascade_record_request
(
    id                 INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time        DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time        DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    platform_id        VARCHAR(64)                            NOT NULL,
    superior_sn        VARCHAR(64)                            NOT NULL,
    cascade_channel_id VARCHAR(64)                            NOT NULL,
    local_device_id    VARCHAR(64)                            NOT NULL,
    local_channel_id   VARCHAR(64)                            NOT NULL,
    local_sn           VARCHAR(64)  DEFAULT NULL,
    start_time         VARCHAR(32)  DEFAULT NULL,
    end_time           VARCHAR(32)  DEFAULT NULL,
    status             INTEGER      DEFAULT 0                 NOT NULL,
    extend             TEXT
);

CREATE INDEX idx_cascade_record_local ON tb_cascade_record_request (local_device_id, status);

CREATE INDEX idx_cascade_record_created ON tb_cascade_record_request (create_time);

CREATE TABLE tb_device_subscription
(
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time      DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time      DATETIME     DEFAULT CURRENT_TIMESTAMP NOT NULL,
    device_id        VARCHAR(64)                            NOT NULL,
    sub_type         VARCHAR(32)                            NOT NULL,
    enabled          INTEGER      DEFAULT 0                 NOT NULL,
    status           INTEGER      DEFAULT 0                 NOT NULL,
    call_id          VARCHAR(255) DEFAULT NULL,
    expires          INTEGER      DEFAULT NULL,
    interval_sec     INTEGER      DEFAULT NULL,
    expire_time      DATETIME     DEFAULT NULL,
    last_notify_time DATETIME     DEFAULT NULL,
    extend           TEXT
);

CREATE UNIQUE INDEX uk_device_subscription ON tb_device_subscription (device_id, sub_type);

CREATE INDEX idx_device_subscription_expire ON tb_device_subscription (status, expire_time);

CREATE TABLE tb_device_position
(
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    create_time   DATETIME    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    update_time   DATETIME    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    device_id     VARCHAR(64)                           NOT NULL,
    channel_id    VARCHAR(64) DEFAULT NULL,
    longitude     VARCHAR(32) DEFAULT NULL,
    latitude      VARCHAR(32) DEFAULT NULL,
    speed         VARCHAR(32) DEFAULT NULL,
    direction     VARCHAR(32) DEFAULT NULL,
    altitude      VARCHAR(32) DEFAULT NULL,
    position_time DATETIME    DEFAULT NULL,
    extend        TEXT
);

CREATE INDEX idx_device_position_device ON tb_device_position (device_id, position_time);
