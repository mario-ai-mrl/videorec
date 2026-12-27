-- VideoRec MVP schema (H2, MySQL compatibility mode).
-- Timestamps are epoch seconds (UTC) so that the demo clock can follow manifest.referenceTime.
-- 中文表/字段注释通过 COMMENT ON 写入 H2 元数据，IDEA 的 Database 视图可直接查看。

CREATE TABLE IF NOT EXISTS meta (
    k VARCHAR(64) PRIMARY KEY,
    v VARCHAR(4000) NOT NULL
);

COMMENT ON TABLE meta IS '数据集元信息（键值对）';
COMMENT ON COLUMN meta.k IS '元信息键：schemaVersion、referenceEpochSeconds、generator、loadedAtEpochSeconds';
COMMENT ON COLUMN meta.v IS '元信息值（统一保存为字符串）';

CREATE TABLE IF NOT EXISTS category (
    id INT PRIMARY KEY,
    name VARCHAR(64) NOT NULL
);

COMMENT ON TABLE category IS '视频类目字典';
COMMENT ON COLUMN category.id IS '类目 ID';
COMMENT ON COLUMN category.name IS '类目中文名称';

CREATE TABLE IF NOT EXISTS app_user (
    id BIGINT PRIMARY KEY,
    username VARCHAR(64) NOT NULL,
    gender VARCHAR(8),
    age INT,
    occupation INT,
    tags VARCHAR(512),
    create_time BIGINT NOT NULL
);

COMMENT ON TABLE app_user IS '平台用户表（MovieLens 用户数据）';
COMMENT ON COLUMN app_user.id IS '用户 ID';
COMMENT ON COLUMN app_user.username IS '用户名';
COMMENT ON COLUMN app_user.gender IS '性别（M/F）';
COMMENT ON COLUMN app_user.age IS '年龄分组编码（沿用 MovieLens 字段）';
COMMENT ON COLUMN app_user.occupation IS '职业编码（沿用 MovieLens 字段）';
COMMENT ON COLUMN app_user.tags IS '偏好标签，多个用 | 分隔';
COMMENT ON COLUMN app_user.create_time IS '创建时间（epoch 秒）';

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

COMMENT ON TABLE video IS '视频信息表（推荐候选池）';
COMMENT ON COLUMN video.id IS '视频 ID';
COMMENT ON COLUMN video.title IS '视频标题';
COMMENT ON COLUMN video.category_id IS '所属类目 ID（category.id）';
COMMENT ON COLUMN video.tags IS '内容标签，多个用 | 分隔';
COMMENT ON COLUMN video.duration_sec IS '视频时长（秒）';
COMMENT ON COLUMN video.author_id IS '作者 ID';
COMMENT ON COLUMN video.author_name IS '作者名称';
COMMENT ON COLUMN video.cover_url IS '封面图片地址';
COMMENT ON COLUMN video.play_count IS '累计播放次数';
COMMENT ON COLUMN video.like_count IS '累计点赞数';
COMMENT ON COLUMN video.status IS '上架状态：1=上架，其他=下架';
COMMENT ON COLUMN video.blacklisted IS '黑名单标记：0=正常，非 0=禁止推荐';
COMMENT ON COLUMN video.publish_time IS '发布时间（epoch 秒）';
COMMENT ON COLUMN video.create_time IS '创建时间（epoch 秒）';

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

COMMENT ON TABLE user_action IS '用户行为表（离线种子 + 线上上报）';
COMMENT ON COLUMN user_action.id IS '行为 ID，自增主键';
COMMENT ON COLUMN user_action.user_id IS '用户 ID';
COMMENT ON COLUMN user_action.video_id IS '视频 ID';
COMMENT ON COLUMN user_action.action_type IS '行为类型：1=曝光，2=点击，3=播放，4=完播，5=点赞，6=收藏，7=分享';
COMMENT ON COLUMN user_action.rating IS '评分（1–5，可为空；种子数据由 MovieLens 评分映射）';
COMMENT ON COLUMN user_action.play_duration_sec IS '播放时长（秒）';
COMMENT ON COLUMN user_action.scene IS '推荐场景：home / related / search / push';
COMMENT ON COLUMN user_action.device IS '设备类型：web / ios / android';
COMMENT ON COLUMN user_action.request_id IS '归因的推荐请求 ID，可为空';
COMMENT ON COLUMN user_action.origin IS '数据来源：seed=离线种子，report=接口上报';
COMMENT ON COLUMN user_action.create_time IS '行为时间（epoch 秒，使用应用演示时钟）';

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

COMMENT ON TABLE rec_log IS '推荐请求日志表（每次推荐响应一条）';
COMMENT ON COLUMN rec_log.request_id IS '推荐请求 ID（主键）';
COMMENT ON COLUMN rec_log.user_id IS '用户 ID';
COMMENT ON COLUMN rec_log.scene IS '推荐场景';
COMMENT ON COLUMN rec_log.device IS '设备类型';
COMMENT ON COLUMN rec_log.items IS '推荐结果明细（JSON）';
COMMENT ON COLUMN rec_log.fallback IS '是否走了兜底（true/false）';
COMMENT ON COLUMN rec_log.fallback_reason IS '兜底原因（未兜底时为空）';
COMMENT ON COLUMN rec_log.cost_ms IS '本次推荐耗时（毫秒）';
COMMENT ON COLUMN rec_log.channel_trace IS '各召回通道的执行轨迹（JSON）';
COMMENT ON COLUMN rec_log.create_time IS '请求时间（epoch 秒，使用应用演示时钟）';

CREATE TABLE IF NOT EXISTS item_similarity (
    item_id BIGINT NOT NULL,
    similar_item_id BIGINT NOT NULL,
    score DOUBLE NOT NULL,
    cooccur INT NOT NULL,
    PRIMARY KEY (item_id, similar_item_id)
);

COMMENT ON TABLE item_similarity IS 'ItemCF 物品相似度表（item_id 的相似邻居）';
COMMENT ON COLUMN item_similarity.item_id IS '源视频 ID';
COMMENT ON COLUMN item_similarity.similar_item_id IS '相似视频 ID';
COMMENT ON COLUMN item_similarity.score IS '相似度分数（ItemCF 余弦相似度）';
COMMENT ON COLUMN item_similarity.cooccur IS '共同正反馈用户数（共现次数）';

CREATE TABLE IF NOT EXISTS hot_video (
    rank_no INT PRIMARY KEY,
    video_id BIGINT NOT NULL,
    score DOUBLE NOT NULL
);

COMMENT ON TABLE hot_video IS '近 7 天热门视频榜（Top 200）';
COMMENT ON COLUMN hot_video.rank_no IS '榜单名次（从 1 开始）';
COMMENT ON COLUMN hot_video.video_id IS '视频 ID';
COMMENT ON COLUMN hot_video.score IS '热度分（近 7 天行为权重之和）';
