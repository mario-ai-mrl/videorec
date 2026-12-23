package com.videorec.config;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Externalised configuration for the recommendation pipeline. Every deployment-varying tunable used
 * by the MVP lives here so that timeouts, quotas, ranking weights and rerank limits can be changed
 * from {@code application.yml} / command-line properties without touching code.
 *
 * <p><b>中文学习说明：</b>`@ConfigurationProperties(prefix = "videorec")` 把 `application.yml` 里
 * `videorec.*` 的 K/V 自动绑定到这个类的嵌套对象上（setter 必须有，Spring Boot 的 JavaBean binding
 * 靠它们）。为什么集中在一个类？可调策略（配额权重、排序权重、超时、打散上限、衰减率）全部来自
 * 配置；README 的表格就是这些字段的说明。`@PostConstruct validate()` 在 Bean 初始化后执行，
 * 对每个可调项做 fail-fast 校验：例如配额 map 必须<b>恰好且按顺序</b>含 hot/itemcf/tag/new（前文
 * 的 CHANNEL_ORDER 与 yml 的 quota 键顺序共同决定配额顺序）、权重必须为正、count 范围合法。
 * 学习时注意两处默认值要同步：Java 字段默认值与 `application.yml` 里的值——实际运行以 yml 为准
 * （它总会覆盖同名字段），Java 默认值只是没写 yml 时的兜底；改默认要两边一起改。这个类本身只是
 * 配置载体，推荐算法读这里各 getter 的配置；配置错误会启动失败（IllegalStateException）。</p>
 */
@ConfigurationProperties(prefix = "videorec")
public class VideoRecProperties {

    public static final List<String> CHANNEL_ORDER = List.of("hot", "itemcf", "tag", "new");

    private String dataDir = ".local";
    private int defaultCount = 20;
    private int maxCount = 50;
    private List<String> allowedScenes = new ArrayList<>(List.of("home", "related", "search", "push"));
    private List<String> allowedDevices = new ArrayList<>(List.of("web", "ios", "android"));
    private Bootstrap bootstrap = new Bootstrap();
    private ClockSettings clock = new ClockSettings();
    private Recall recall = new Recall();
    private Ranking ranking = new Ranking();
    private Rerank rerank = new Rerank();
    private ItemCf itemcf = new ItemCf();
    private Tag tag = new Tag();
    private NewContent newContent = new NewContent();

    @PostConstruct
    public void validate() {
        // 所有 require 都用同一个 IllegalArgumentException 风格的 IllegalStateException，消息里点明
        // 具体配置键。这样配错时启动日志一眼能定位（而不是线上运行到某条请求才 NPE/除零）。
        require(maxCount >= 1, "videorec.max-count must be >= 1");
        require(defaultCount >= 1 && defaultCount <= maxCount,
                "videorec.default-count must be within [1, videorec.max-count]");
        require(allowedScenes != null && !allowedScenes.isEmpty(), "videorec.allowed-scenes must not be empty");
        require(allowedDevices != null && !allowedDevices.isEmpty(), "videorec.allowed-devices must not be empty");

        require(recall.channelTimeoutMs > 0, "videorec.recall.channel-timeout-ms must be > 0");
        require(recall.overallTimeoutMs > 0, "videorec.recall.overall-timeout-ms must be > 0");
        require(recall.poolSize >= 1, "videorec.recall.pool-size must be >= 1");
        require(recall.executorThreads >= 1, "videorec.recall.executor-threads must be >= 1");
        require(recall.executorQueueCapacity >= 1, "videorec.recall.executor-queue-capacity must be >= 1");
        Set<String> quotaKeys = recall.quota == null ? Set.of() : recall.quota.keySet();
        // 用 LinkedHashSet 比较：既要求键集合恰好是这四个通道，也要求 yml 里的书写顺序一致
        // （LinkedHashMap 保序，Order 就是 allocate/fuse 的顺序）。少一个/多一个/换顺序都会启动失败。
        require(new LinkedHashSet<>(CHANNEL_ORDER).equals(quotaKeys),
                "videorec.recall.quota must declare exactly these channels in order: " + CHANNEL_ORDER);
        double totalWeight = 0;
        // 权重允许任意正数（不必和为 1）；allocate 时会按总权重归一后按最大余数法分配整数配额。
        for (Map.Entry<String, Double> e : recall.quota.entrySet()) {
            require(e.getValue() != null && e.getValue() > 0,
                    "videorec.recall.quota." + e.getKey() + " must be > 0");
            totalWeight += e.getValue();
        }
        require(totalWeight > 0, "videorec.recall.quota weights must sum to a positive number");

        require(ranking.recallWeight >= 0 && ranking.hotWeight >= 0 && ranking.freshnessWeight >= 0,
                "videorec.ranking weights must be >= 0");
        require(ranking.recallWeight + ranking.hotWeight + ranking.freshnessWeight > 0,
                "videorec.ranking weights must not all be zero");
        require(ranking.freshnessHalfLifeDays > 0, "videorec.ranking.freshness-half-life-days must be > 0");

        require(rerank.watchedWindowDays >= 0, "videorec.rerank.watched-window-days must be >= 0");
        require(rerank.watchedActionTypes != null, "videorec.rerank.watched-action-types must not be null");
        require(rerank.maxPerAuthor >= 1, "videorec.rerank.max-per-author must be >= 1");
        require(rerank.maxPerCategory >= 1, "videorec.rerank.max-per-category must be >= 1");
        require(rerank.diversityWindow >= 1, "videorec.rerank.diversity-window must be >= 1");

        require(itemcf.seedLimit >= 1, "videorec.itemcf.seed-limit must be >= 1");
        require(itemcf.seedDecay > 0 && itemcf.seedDecay <= 1, "videorec.itemcf.seed-decay must be in (0, 1]");
        require(tag.historyLimit >= 1, "videorec.tag.history-limit must be >= 1");
        require(tag.historyDecay > 0 && tag.historyDecay <= 1, "videorec.tag.history-decay must be in (0, 1]");
        require(tag.topTags >= 1, "videorec.tag.top-tags must be >= 1");
        require(newContent.windowDays > 0, "videorec.new-content.window-days must be > 0");
        require(newContent.freshnessWeight >= 0 && newContent.popularityWeight >= 0,
                "videorec.new-content weights must be >= 0");
        require(newContent.freshnessWeight + newContent.popularityWeight > 0,
                "videorec.new-content weights must not both be zero");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("Invalid configuration: " + message);
        }
    }

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public int getDefaultCount() {
        return defaultCount;
    }

    public void setDefaultCount(int defaultCount) {
        this.defaultCount = defaultCount;
    }

    public int getMaxCount() {
        return maxCount;
    }

    public void setMaxCount(int maxCount) {
        this.maxCount = maxCount;
    }

    public List<String> getAllowedScenes() {
        return allowedScenes;
    }

    public void setAllowedScenes(List<String> allowedScenes) {
        this.allowedScenes = allowedScenes;
    }

    public List<String> getAllowedDevices() {
        return allowedDevices;
    }

    public void setAllowedDevices(List<String> allowedDevices) {
        this.allowedDevices = allowedDevices;
    }

    public Bootstrap getBootstrap() {
        return bootstrap;
    }

    public void setBootstrap(Bootstrap bootstrap) {
        this.bootstrap = bootstrap;
    }

    public ClockSettings getClock() {
        return clock;
    }

    public void setClock(ClockSettings clock) {
        this.clock = clock;
    }

    public Recall getRecall() {
        return recall;
    }

    public void setRecall(Recall recall) {
        this.recall = recall;
    }

    public Ranking getRanking() {
        return ranking;
    }

    public void setRanking(Ranking ranking) {
        this.ranking = ranking;
    }

    public Rerank getRerank() {
        return rerank;
    }

    public void setRerank(Rerank rerank) {
        this.rerank = rerank;
    }

    public ItemCf getItemcf() {
        return itemcf;
    }

    public void setItemcf(ItemCf itemcf) {
        this.itemcf = itemcf;
    }

    public Tag getTag() {
        return tag;
    }

    public void setTag(Tag tag) {
        this.tag = tag;
    }

    public NewContent getNewContent() {
        return newContent;
    }

    public void setNewContent(NewContent newContent) {
        this.newContent = newContent;
    }

    public static class Bootstrap {
        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    public static class ClockSettings {
        private String fixedInstant = "";

        public String getFixedInstant() {
            return fixedInstant;
        }

        public void setFixedInstant(String fixedInstant) {
            this.fixedInstant = fixedInstant;
        }
    }

    public static class Recall {
        private int channelTimeoutMs = 20;
        private int overallTimeoutMs = 120;
        private int poolSize = 200;
        private LinkedHashMap<String, Double> quota = defaultQuota();
        private int executorThreads = 32;
        private int executorQueueCapacity = 2000;

        private static LinkedHashMap<String, Double> defaultQuota() {
            LinkedHashMap<String, Double> q = new LinkedHashMap<>();
            q.put("hot", 0.30);
            q.put("itemcf", 0.40);
            q.put("tag", 0.20);
            q.put("new", 0.10);
            return q;
        }

        public int getChannelTimeoutMs() {
            return channelTimeoutMs;
        }

        public void setChannelTimeoutMs(int channelTimeoutMs) {
            this.channelTimeoutMs = channelTimeoutMs;
        }

        public int getOverallTimeoutMs() {
            return overallTimeoutMs;
        }

        public void setOverallTimeoutMs(int overallTimeoutMs) {
            this.overallTimeoutMs = overallTimeoutMs;
        }

        public int getPoolSize() {
            return poolSize;
        }

        public void setPoolSize(int poolSize) {
            this.poolSize = poolSize;
        }

        public LinkedHashMap<String, Double> getQuota() {
            return quota;
        }

        public void setQuota(LinkedHashMap<String, Double> quota) {
            this.quota = quota;
        }

        public int getExecutorThreads() {
            return executorThreads;
        }

        public void setExecutorThreads(int executorThreads) {
            this.executorThreads = executorThreads;
        }

        public int getExecutorQueueCapacity() {
            return executorQueueCapacity;
        }

        public void setExecutorQueueCapacity(int executorQueueCapacity) {
            this.executorQueueCapacity = executorQueueCapacity;
        }
    }

    public static class Ranking {
        private double recallWeight = 0.60;
        private double hotWeight = 0.25;
        private double freshnessWeight = 0.15;
        private double freshnessHalfLifeDays = 30;

        public double getRecallWeight() {
            return recallWeight;
        }

        public void setRecallWeight(double recallWeight) {
            this.recallWeight = recallWeight;
        }

        public double getHotWeight() {
            return hotWeight;
        }

        public void setHotWeight(double hotWeight) {
            this.hotWeight = hotWeight;
        }

        public double getFreshnessWeight() {
            return freshnessWeight;
        }

        public void setFreshnessWeight(double freshnessWeight) {
            this.freshnessWeight = freshnessWeight;
        }

        public double getFreshnessHalfLifeDays() {
            return freshnessHalfLifeDays;
        }

        public void setFreshnessHalfLifeDays(double freshnessHalfLifeDays) {
            this.freshnessHalfLifeDays = freshnessHalfLifeDays;
        }
    }

    public static class Rerank {
        private int watchedWindowDays = 7;
        private Set<Integer> watchedActionTypes = new LinkedHashSet<>(List.of(3, 4, 5, 6, 7));
        private int maxPerAuthor = 2;
        private int maxPerCategory = 4;
        private int diversityWindow = 3;

        public int getWatchedWindowDays() {
            return watchedWindowDays;
        }

        public void setWatchedWindowDays(int watchedWindowDays) {
            this.watchedWindowDays = watchedWindowDays;
        }

        public Set<Integer> getWatchedActionTypes() {
            return watchedActionTypes;
        }

        public void setWatchedActionTypes(Set<Integer> watchedActionTypes) {
            this.watchedActionTypes = watchedActionTypes;
        }

        public int getMaxPerAuthor() {
            return maxPerAuthor;
        }

        public void setMaxPerAuthor(int maxPerAuthor) {
            this.maxPerAuthor = maxPerAuthor;
        }

        public int getMaxPerCategory() {
            return maxPerCategory;
        }

        public void setMaxPerCategory(int maxPerCategory) {
            this.maxPerCategory = maxPerCategory;
        }

        public int getDiversityWindow() {
            return diversityWindow;
        }

        public void setDiversityWindow(int diversityWindow) {
            this.diversityWindow = diversityWindow;
        }
    }

    public static class ItemCf {
        private int seedLimit = 20;
        private double seedDecay = 0.85;

        public int getSeedLimit() {
            return seedLimit;
        }

        public void setSeedLimit(int seedLimit) {
            this.seedLimit = seedLimit;
        }

        public double getSeedDecay() {
            return seedDecay;
        }

        public void setSeedDecay(double seedDecay) {
            this.seedDecay = seedDecay;
        }
    }

    public static class Tag {
        private int historyLimit = 100;
        private double historyDecay = 0.97;
        private int topTags = 5;

        public int getHistoryLimit() {
            return historyLimit;
        }

        public void setHistoryLimit(int historyLimit) {
            this.historyLimit = historyLimit;
        }

        public double getHistoryDecay() {
            return historyDecay;
        }

        public void setHistoryDecay(double historyDecay) {
            this.historyDecay = historyDecay;
        }

        public int getTopTags() {
            return topTags;
        }

        public void setTopTags(int topTags) {
            this.topTags = topTags;
        }
    }

    public static class NewContent {
        private int windowDays = 14;
        private double freshnessWeight = 0.42;
        private double popularityWeight = 0.18;

        public int getWindowDays() {
            return windowDays;
        }

        public void setWindowDays(int windowDays) {
            this.windowDays = windowDays;
        }

        public double getFreshnessWeight() {
            return freshnessWeight;
        }

        public void setFreshnessWeight(double freshnessWeight) {
            this.freshnessWeight = freshnessWeight;
        }

        public double getPopularityWeight() {
            return popularityWeight;
        }

        public void setPopularityWeight(double popularityWeight) {
            this.popularityWeight = popularityWeight;
        }
    }
}
