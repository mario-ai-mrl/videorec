-- VideoRec MVP schema (H2, MySQL compatibility mode).
-- Timestamps are epoch seconds (UTC) so that the demo clock can follow manifest.referenceTime.

CREATE TABLE IF NOT EXISTS meta (
    k VARCHAR(64) PRIMARY KEY,
    v VARCHAR(4000) NOT NULL
);

CREATE TABLE IF NOT EXISTS category (
    id INT PRIMARY KEY,
    name VARCHAR(64) NOT NULL
);

CREATE TABLE IF NOT EXISTS app_user (
    id BIGINT PRIMARY KEY,
    username VARCHAR(64) NOT NULL,
    gender VARCHAR(8),
    age INT,
    occupation INT,
    tags VARCHAR(512),
    create_time BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS video (
    id BIGINT PRIMARY KEY,
    title VARCHAR(255) NOT NULL,
    category_id INT NOT NULL,
    tags VARCHAR(512) NOT NULL,
    duration_sec INT NOT NULL,
    author_id BIGINT NOT NULL,
    author_name VARCHAR(64) NOT NULL,
    cover_url VARCHAR(255) NOT NULL,
    play_count BIGINT NOT NULL DEFAULT 0,
    like_count BIGINT NOT NULL DEFAULT 0,
    status TINYINT NOT NULL DEFAULT 1,
    blacklisted TINYINT NOT NULL DEFAULT 0,
    publish_time BIGINT NOT NULL,
    create_time BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_video_category ON video(category_id, status, blacklisted);

CREATE TABLE IF NOT EXISTS user_action (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    video_id BIGINT NOT NULL,
    action_type INT NOT NULL,
    rating INT,
    play_duration_sec INT NOT NULL DEFAULT 0,
    scene VARCHAR(32) NOT NULL DEFAULT 'home',
    device VARCHAR(32) NOT NULL DEFAULT 'web',
    request_id VARCHAR(64),
    origin VARCHAR(16) NOT NULL DEFAULT 'seed',
    create_time BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_action_user_time ON user_action(user_id, create_time);
CREATE INDEX IF NOT EXISTS idx_action_user_type_time ON user_action(user_id, action_type, create_time);
CREATE INDEX IF NOT EXISTS idx_action_request ON user_action(request_id);

CREATE TABLE IF NOT EXISTS rec_log (
    request_id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    scene VARCHAR(32),
    device VARCHAR(32),
    items CLOB NOT NULL,
    fallback BOOLEAN NOT NULL,
    fallback_reason VARCHAR(64),
    cost_ms DOUBLE NOT NULL,
    channel_trace CLOB,
    create_time BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_rec_log_user_time ON rec_log(user_id, create_time);

CREATE TABLE IF NOT EXISTS item_similarity (
    item_id BIGINT NOT NULL,
    similar_item_id BIGINT NOT NULL,
    score DOUBLE NOT NULL,
    cooccur INT NOT NULL,
    PRIMARY KEY (item_id, similar_item_id)
);

CREATE TABLE IF NOT EXISTS hot_video (
    rank_no INT PRIMARY KEY,
    video_id BIGINT NOT NULL,
    score DOUBLE NOT NULL
);
