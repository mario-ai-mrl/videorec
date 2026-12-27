(function () {
    'use strict';

    const API = {
        recommend: '/api/v1/recommend',
        action: '/api/v1/action/report',
        actionState: '/api/v1/action/state',
        health: '/api/v1/health'
    };

    const DEFAULT_USER_ID = '1';
    const REQUEST_COUNT = 20;
    const CATEGORY_PREVIEW_LIMIT = 6;
    const SEARCH_PLACEHOLDER_CATEGORY = '未分类';
    const NO_AUTHOR = '佚名';

    const CHANNEL_META = {
        hot: { label: '全站热门', color: '#ff8f70' },
        itemcf: { label: '相似口味', color: '#8eafff' },
        tag: { label: '兴趣标签', color: '#f3c46b' },
        new: { label: '新鲜上架', color: '#7bdca5' },
        fallback_hot: { label: '热门兜底', color: '#ff8f70' },
        fallback: { label: '热门兜底', color: '#ff8f70' }
    };

    const CHANNEL_STATUS = {
        ok: '正常',
        timeout: '超时',
        error: '异常',
        rejected: '已拒绝',
        skipped: '已跳过'
    };

    const FALLBACK_REASONS = {
        missing_user: '片库里还没有这位观众，暂时无法做个性化，先用全站热门补位。',
        no_history: '这位观众还没有可用的行为记录，先用全站热门补位。',
        overall_timeout: '个性化召回触发了整体超时保护，先由全站热门补位。',
        recall_error: '个性化召回出现异常，系统已自动降级为全站热门。',
        filtered_empty: '个性化候选经过过滤和去重后没有剩余，改用全站热门补位。',
        internal_error: '推荐流程遇到未预期的错误，已安全降级为全站热门。'
    };

    const SORT_LABELS = {
        recommended: '推荐顺序',
        'score-desc': '按推荐分从高到低',
        'duration-asc': '按时长从短到长',
        'duration-desc': '按时长从长到短'
    };

    const ACTION_META = {
        2: {
            label: '打开详情',
            done: '已打开',
            icon: 'i-info',
            successDetail: '已记下这次点击。'
        },
        3: {
            label: '播放预览',
            done: '已播放',
            icon: 'i-play',
            successDetail: '已记下这次播放；下次「重新推荐」时，这部会从片单里避开。'
        },
        4: {
            label: '看完',
            done: '已看完',
            icon: 'i-check',
            successDetail: '看完已记录；下次「重新推荐」时会避开这部。'
        },
        5: {
            label: '喜欢',
            done: '已喜欢',
            icon: 'i-heart',
            successDetail: '已记下你的口味，下次推荐会更懂你。'
        },
        6: {
            label: '收藏',
            done: '已收藏',
            icon: 'i-bookmark',
            successDetail: '已加入你的收藏信号，下次推荐会避开重复内容。'
        }
    };

    const POSITIVE_ACTION_TYPES = [4, 5, 6];
    const RECORD_BADGE_ORDER = [5, 6, 4];

    const state = {
        userId: DEFAULT_USER_ID,
        data: null,
        loading: false,
        requestSeq: 0,
        requestController: null,
        activeCategory: '',
        query: '',
        sort: 'recommended',
        showAllCategories: false,
        acted: new Set(),
        pending: new Set(),
        userActions: [],
        actionLoading: false,
        actionSeq: 0,
        actionController: null,
        actionError: ''
    };

    const player = {
        videoId: null,
        duration: 1,
        elapsed: 0,
        playing: false,
        lastTick: 0,
        timer: null
    };

    const els = {};

    function byId(id) {
        return document.getElementById(id);
    }

    function cacheElements() {
        els.hero = byId('hero');
        els.refreshBtn = byId('refreshBtn');
        els.categoryChips = byId('categoryChips');
        els.searchInput = byId('searchInput');
        els.sortSelect = byId('sortSelect');
        els.resultSummary = byId('resultSummary');
        els.clearFilters = byId('clearFilters');
        els.grid = byId('grid');
        els.emptyState = byId('emptyState');
        els.userForm = byId('userForm');
        els.userIdInput = byId('userIdInput');
        els.explainSummary = byId('explainSummary');
        els.fallbackNotice = byId('fallbackNotice');
        els.fallbackReasonText = byId('fallbackReasonText');
        els.channelList = byId('channelList');
        els.costMs = byId('costMs');
        els.sourceMode = byId('sourceMode');
        els.requestId = byId('requestId');
        els.copyRequestBtn = byId('copyRequestBtn');
        els.recordsBtn = byId('recordsBtn');
        els.recordsCount = byId('recordsCount');
        els.recordsDialog = byId('recordsDialog');
        els.recordsContent = byId('recordsContent');
        els.healthStats = byId('healthStats');
        els.toastRegion = byId('toastRegion');
        els.detailDialog = byId('detailDialog');
        els.detailContent = byId('detailContent');
        els.playerDialog = byId('playerDialog');
        els.playerContent = byId('playerContent');
        els.refreshLabel = els.refreshBtn.querySelector('[data-refresh-label]');
        els.emptyTitle = els.emptyState.querySelector('h3');
        els.emptyText = els.emptyState.querySelector('p');
        els.emptyClearBtn = els.emptyState.querySelector('[data-clear-filters]');
    }

    /* ---------- 文本与格式工具 ---------- */

    function escapeHtml(value) {
        return String(value == null ? '' : value).replace(/[&<>"']/g, function (character) {
            return {
                '&': '&amp;',
                '<': '&lt;',
                '>': '&gt;',
                '"': '&quot;',
                "'": '&#39;'
            }[character];
        });
    }

    function textOf(value, fallback) {
        const text = typeof value === 'string' ? value.trim() : '';
        return text || fallback;
    }

    function titleOf(item) {
        return textOf(item && item.title, '未命名影片');
    }

    function categoryOf(item) {
        return textOf(item && item.categoryName, SEARCH_PLACEHOLDER_CATEGORY);
    }

    function authorOf(item) {
        return textOf(item && item.authorName, NO_AUTHOR);
    }

    function reasonOf(item) {
        return textOf(item && item.reason, '综合推荐分靠前。');
    }

    function formatScore(value) {
        const numeric = Number(value);
        return Number.isFinite(numeric) ? numeric.toFixed(4) : '—';
    }

    function formatInteger(value) {
        const numeric = Number(value);
        return Number.isFinite(numeric) ? Math.round(numeric).toLocaleString('zh-CN') : '—';
    }

    function formatMs(value) {
        const numeric = Number(value);
        if (!Number.isFinite(numeric)) {
            return '—';
        }
        return (numeric >= 100 ? String(Math.round(numeric)) : String(Number(numeric.toFixed(1)))) + ' ms';
    }

    function formatClock(totalSeconds) {
        let seconds = Math.max(0, Math.floor(Number(totalSeconds) || 0));
        const hours = Math.floor(seconds / 3600);
        seconds -= hours * 3600;
        const minutes = Math.floor(seconds / 60);
        seconds -= minutes * 60;
        const tail = String(minutes).padStart(2, '0') + ':' + String(seconds).padStart(2, '0');
        return hours > 0 ? hours + ':' + tail : tail;
    }

    function coverSrc(item) {
        const fallback = '/covers/' + encodeURIComponent(String(item && item.videoId != null ? item.videoId : '')) + '.svg';
        const raw = item && typeof item.coverUrl === 'string' ? item.coverUrl.trim() : '';
        if (raw && raw.charAt(0) === '/' && raw.charAt(1) !== '/') {
            return raw;
        }
        return fallback;
    }

    function channelsOf(item) {
        const channels = [];
        if (item && Array.isArray(item.recallChannels)) {
            item.recallChannels.forEach(function (channel) {
                if (typeof channel === 'string' && channel.trim() && channels.indexOf(channel) === -1) {
                    channels.push(channel);
                }
            });
        }
        if (!channels.length && item && typeof item.recallChannel === 'string' && item.recallChannel.trim()) {
            channels.push(item.recallChannel);
        }
        return channels;
    }

    function channelMeta(channel) {
        return CHANNEL_META[channel] || { label: textOf(channel, '智能推荐'), color: '#c3b0ff' };
    }

    function channelLabel(channel) {
        return channelMeta(channel).label;
    }

    function channelsLabel(item) {
        const channels = channelsOf(item);
        return channels.length
            ? channels.map(channelLabel).join(' · ')
            : '智能推荐';
    }

    function fallbackReasonText(code) {
        return FALLBACK_REASONS[code] || '个性化召回这次没有给出可用结果，系统自动改用全站热门补位。';
    }

    function positionText(item) {
        const position = Number(item && item.position);
        return Number.isFinite(position) && position > 0 ? '第 ' + position + ' 位' : '个性推荐';
    }

    function normalizeUserId(raw) {
        const trimmed = String(raw == null ? '' : raw).trim();
        if (!/^\d{1,16}$/.test(trimmed)) {
            return '';
        }
        const normalized = trimmed.replace(/^0+(?=\d)/, '');
        return normalized === '0' ? '' : normalized;
    }

    function readUserIdFromLocation() {
        const fromUrl = normalizeUserId(new URLSearchParams(window.location.search).get('userId'));
        return fromUrl || DEFAULT_USER_ID;
    }

    function toJsonUserId(userId) {
        const numeric = Number(userId);
        return Number.isSafeInteger(numeric) ? numeric : String(userId);
    }

    function actionKey(userId, videoId, actionType) {
        return String(userId) + ':' + String(videoId) + ':' + String(actionType);
    }

    function getItemById(videoId) {
        const targetId = String(videoId);
        if (state.data && Array.isArray(state.data.items)) {
            const recommended = state.data.items.find(function (item) {
                return String(item.videoId) === targetId;
            });
            if (recommended) {
                return recommended;
            }
        }
        return state.userActions.find(function (item) {
            return String(item.videoId) === targetId;
        }) || null;
    }

    function isPositiveAction(actionType) {
        return POSITIVE_ACTION_TYPES.indexOf(Number(actionType)) !== -1;
    }

    function hasActiveFilters() {
        return Boolean(state.query || state.activeCategory || state.sort !== 'recommended');
    }

    /* ---------- 轻提示 ---------- */

    function showToast(message, tone, detail) {
        const isError = tone === 'error';
        const toast = document.createElement('div');
        toast.className = 'toast' + (isError ? ' toast-error' : '');
        toast.setAttribute('role', isError ? 'alert' : 'status');
        toast.innerHTML =
            '<span class="toast-icon" aria-hidden="true">' +
                '<svg class="icon"><use href="#' + (isError ? 'i-warning' : 'i-check') + '"></use></svg>' +
            '</span>' +
            '<span class="toast-main">' +
                '<strong class="toast-message">' + escapeHtml(message) + '</strong>' +
                (detail ? '<span class="toast-detail">' + escapeHtml(detail) + '</span>' : '') +
            '</span>';
        els.toastRegion.appendChild(toast);

        while (els.toastRegion.children.length > 4) {
            els.toastRegion.firstElementChild.remove();
        }

        window.requestAnimationFrame(function () {
            toast.classList.add('is-visible');
        });

        const removeToast = function () {
            if (!toast.isConnected) {
                return;
            }
            toast.classList.remove('is-visible');
            toast.classList.add('is-leaving');
            window.setTimeout(function () {
                toast.remove();
            }, 260);
        };

        window.setTimeout(removeToast, isError ? 6500 : 4500);
    }

    /* ---------- 弹窗与最上层提示 ---------- */

    function syncTopLayerUi() {
        const openDialog = [els.playerDialog, els.detailDialog, els.recordsDialog].find(function (dialog) {
            return dialog.open;
        });
        document.body.classList.toggle('modal-open', Boolean(openDialog));

        if (openDialog) {
            if (els.toastRegion.parentElement !== openDialog) {
                openDialog.appendChild(els.toastRegion);
            }
        } else if (els.toastRegion.parentElement !== document.body) {
            document.body.appendChild(els.toastRegion);
        }
    }

    /* ---------- 我的记录 ---------- */

    function formatRecordTime(epochSeconds) {
        const seconds = Number(epochSeconds);
        if (!Number.isFinite(seconds) || seconds <= 0) {
            return '时间未知';
        }
        const date = new Date(seconds * 1000);
        if (Number.isNaN(date.getTime())) {
            return '时间未知';
        }
        const pad = function (value) {
            return String(value).padStart(2, '0');
        };
        return date.getFullYear() + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate()) +
            ' ' + pad(date.getHours()) + ':' + pad(date.getMinutes());
    }

    function recordActionTypes(item) {
        if (!item || !Array.isArray(item.actionTypes)) {
            return [];
        }
        return Array.from(new Set(item.actionTypes.map(Number).filter(isPositiveAction)));
    }

    function recordBadgeMarkup(actionType) {
        const meta = ACTION_META[actionType];
        if (!meta) {
            return '';
        }
        const tone = actionType === 5 ? 'is-like' : actionType === 6 ? 'is-favorite' : 'is-finish';
        return (
            '<span class="record-badge ' + tone + '">' +
                '<svg class="icon" aria-hidden="true"><use href="#' + meta.icon + '"></use></svg>' +
                meta.done +
            '</span>'
        );
    }

    function recordCardMarkup(item) {
        const id = escapeHtml(String(item.videoId));
        const title = escapeHtml(titleOf(item));
        const types = recordActionTypes(item);
        const badges = RECORD_BADGE_ORDER.filter(function (actionType) {
            return types.indexOf(actionType) !== -1;
        }).map(recordBadgeMarkup).join('');

        return (
            '<article class="record-card">' +
                '<div class="record-cover">' +
                    '<img src="' + escapeHtml(coverSrc(item)) + '" alt="' + title + ' 的封面" width="480" height="270" loading="lazy" decoding="async">' +
                '</div>' +
                '<div class="record-main">' +
                    '<h3 class="record-title">' + title + '</h3>' +
                    '<div class="record-badges">' + badges + '</div>' +
                    '<div class="record-meta">' +
                        '<span><svg class="icon" aria-hidden="true"><use href="#i-clock"></use></svg>' + formatClock(item.duration) + '</span>' +
                        '<span class="meta-dot" aria-hidden="true"></span>' +
                        '<span>' + escapeHtml(categoryOf(item)) + '</span>' +
                        '<span class="meta-dot" aria-hidden="true"></span>' +
                        '<span>作者 · ' + escapeHtml(authorOf(item)) + '</span>' +
                    '</div>' +
                    '<div class="record-foot">' +
                        '<span class="record-time">最近记录 · ' + escapeHtml(formatRecordTime(item.lastActionTime)) + '</span>' +
                        '<div class="record-actions">' +
                            '<button class="btn btn-outline btn-compact" type="button" data-open-detail data-video-id="' + id + '">' +
                                '查看详情' +
                                '<svg class="icon" aria-hidden="true"><use href="#i-arrow"></use></svg>' +
                            '</button>' +
                            '<button class="btn btn-primary btn-compact" type="button" data-play data-video-id="' + id + '">' +
                                '<svg class="icon" aria-hidden="true"><use href="#i-play"></use></svg>' +
                                '模拟播放' +
                            '</button>' +
                        '</div>' +
                    '</div>' +
                '</div>' +
            '</article>'
        );
    }

    function recordsSkeletonMarkup() {
        return (
            '<div class="records-list" aria-hidden="true">' +
                new Array(3).fill(
                    '<div class="record-card is-skeleton">' +
                        '<div class="skeleton record-skeleton-cover"></div>' +
                        '<div class="record-skeleton-body">' +
                            '<div class="skeleton sk-line sk-w-52"></div>' +
                            '<div class="skeleton sk-line sk-w-36"></div>' +
                            '<div class="skeleton sk-line sk-w-68"></div>' +
                        '</div>' +
                    '</div>'
                ).join('') +
            '</div>'
        );
    }

    function recordsMarkup() {
        const items = state.userActions;
        const loading = state.actionLoading;
        const error = state.actionError;
        const counts = { like: 0, favorite: 0, finish: 0 };

        items.forEach(function (item) {
            const types = recordActionTypes(item);
            if (types.indexOf(5) !== -1) {
                counts.like += 1;
            }
            if (types.indexOf(6) !== -1) {
                counts.favorite += 1;
            }
            if (types.indexOf(4) !== -1) {
                counts.finish += 1;
            }
        });

        const stats = items.length
            ? (
                '<div class="records-stats" aria-label="互动记录统计">' +
                    '<span class="records-stat">共 <strong>' + items.length + '</strong> 部</span>' +
                    '<span class="records-stat is-like">喜欢 <strong>' + counts.like + '</strong></span>' +
                    '<span class="records-stat is-favorite">收藏 <strong>' + counts.favorite + '</strong></span>' +
                    '<span class="records-stat is-finish">看完 <strong>' + counts.finish + '</strong></span>' +
                '</div>'
            )
            : '';

        const notice = error
            ? (
                '<div class="records-notice" role="alert">' +
                    '<svg class="icon" aria-hidden="true"><use href="#i-warning"></use></svg>' +
                    '<div>' +
                        '<strong>记录状态没能读取</strong>' +
                        '<p>' + escapeHtml(error) + '</p>' +
                    '</div>' +
                    '<button class="text-btn" type="button" data-records-retry>重试</button>' +
                '</div>'
            )
            : '';

        let content = '';
        if (items.length) {
            content = '<div class="records-list">' + items.map(recordCardMarkup).join('') + '</div>';
        } else if (loading) {
            content = recordsSkeletonMarkup();
        } else if (!error) {
            content = (
                '<div class="records-empty">' +
                    '<span class="records-empty-icon" aria-hidden="true"><svg class="icon"><use href="#i-heart"></use></svg></span>' +
                    '<h3>还没有留下互动记录</h3>' +
                    '<p>喜欢、收藏或看完一部影片后，它会按观众 ID 出现在这里；刷新页面或切换观众后，状态也会恢复。</p>' +
                    '<button class="btn btn-outline btn-compact" type="button" data-close-dialog>去片单里挑一部</button>' +
                '</div>'
            );
        }

        return (
            '<div class="modal-topbar">' +
                '<span class="modal-kicker"><svg class="icon" aria-hidden="true"><use href="#i-bookmark"></use></svg>MY RECORDS · 我的记录</span>' +
                '<button class="icon-button" type="button" data-close-dialog aria-label="关闭我的记录">' +
                    '<svg class="icon" aria-hidden="true"><use href="#i-close"></use></svg>' +
                '</button>' +
            '</div>' +
            '<div class="records-body">' +
                '<div class="records-heading">' +
                    '<p class="records-eyebrow">观众 #' + escapeHtml(state.userId) + ' · 按 ID 保存</p>' +
                    '<h2 id="recordsTitle">我的记录</h2>' +
                    '<p class="records-intro">喜欢、收藏与看完由服务端按观众 ID 保存。刷新页面或切回这位观众，影片与详情里的按钮状态会自动恢复。</p>' +
                '</div>' +
                stats +
                notice +
                content +
            '</div>'
        );
    }

    function renderRecordsButton() {
        const count = state.userActions.length;
        const loading = state.actionLoading;
        const failed = Boolean(state.actionError);
        let countText = String(count);
        if (loading && !count) {
            countText = '…';
        } else if (failed && !count) {
            countText = '!';
        }

        els.recordsCount.textContent = countText;
        els.recordsBtn.classList.toggle('is-loading', loading);
        els.recordsBtn.classList.toggle('has-error', failed);
        els.recordsBtn.setAttribute('aria-busy', loading ? 'true' : 'false');
        els.recordsBtn.setAttribute(
            'aria-label',
            '查看观众 #' + state.userId + ' 的喜欢、收藏与看完记录' + (failed && !count ? '，暂时无法读取' : '，共 ' + count + ' 部')
        );
        els.recordsBtn.title = failed ? state.actionError : '按观众 ID 保存在服务端的喜欢、收藏与看完记录';
    }

    function renderRecordsDialog() {
        if (!els.recordsDialog.open) {
            return;
        }
        const scrollTop = els.recordsContent.scrollTop;
        els.recordsContent.innerHTML = recordsMarkup();
        els.recordsContent.setAttribute('aria-busy', state.actionLoading ? 'true' : 'false');
        els.recordsContent.scrollTop = scrollTop;
    }

    function openRecordsDialog() {
        if (els.playerDialog.open) {
            els.playerDialog.close();
        }
        if (els.detailDialog.open) {
            els.detailDialog.close();
        }
        if (!els.recordsDialog.open) {
            els.recordsDialog.showModal();
            els.recordsContent.scrollTop = 0;
        }
        renderRecordsDialog();
        syncTopLayerUi();
        void loadActionState();
    }

    /* ---------- 骨架屏 ---------- */

    function heroSkeletonMarkup() {
        return (
            '<div class="hero-art skeleton" aria-hidden="true"></div>' +
            '<div class="hero-copy" aria-hidden="true">' +
                '<div class="skeleton sk-line sk-w-36"></div>' +
                '<div class="skeleton sk-title"></div>' +
                '<div class="skeleton sk-title sk-title-short"></div>' +
                '<div class="skeleton sk-line sk-w-52"></div>' +
                '<div class="skeleton sk-block"></div>' +
                '<div class="skeleton sk-line sk-w-28"></div>' +
            '</div>'
        );
    }

    function cardSkeletonMarkup() {
        return (
            '<div class="card-skeleton" aria-hidden="true">' +
                '<div class="skeleton sk-cover"></div>' +
                '<div class="card-skeleton-body">' +
                    '<div class="skeleton sk-line sk-w-80"></div>' +
                    '<div class="skeleton sk-line sk-w-52"></div>' +
                    '<div class="skeleton sk-line sk-w-68"></div>' +
                    '<div class="skeleton sk-line sk-w-36"></div>' +
                '</div>' +
            '</div>'
        );
    }

    function renderLoadingState() {
        els.hero.className = 'hero';
        els.hero.setAttribute('aria-busy', 'true');
        els.hero.innerHTML = heroSkeletonMarkup();

        els.grid.className = 'video-grid';
        els.grid.hidden = false;
        els.grid.setAttribute('aria-busy', 'true');
        els.grid.innerHTML = new Array(8).fill(cardSkeletonMarkup()).join('');
        els.emptyState.hidden = true;

        els.categoryChips.innerHTML = new Array(6).fill(
            '<span class="skeleton chip-skeleton" aria-hidden="true"></span>'
        ).join('');

        els.resultSummary.textContent = '正在准备你的片单…';
        els.clearFilters.hidden = true;

        els.explainSummary.textContent = '正在整理本次推荐路径…';
        els.explainSummary.classList.add('is-loading');
        els.fallbackNotice.hidden = true;
        els.fallbackReasonText.textContent = '';
        els.fallbackReasonText.removeAttribute('title');
        els.channelList.innerHTML = new Array(4).fill(
            '<div class="skeleton channel-skeleton" aria-hidden="true"></div>'
        ).join('');
        els.costMs.textContent = '—';
        els.sourceMode.textContent = '—';
        els.requestId.textContent = '—';
        els.requestId.removeAttribute('title');
        els.copyRequestBtn.disabled = true;
    }

    function setLoadingChrome(isLoading) {
        els.refreshBtn.disabled = isLoading;
        els.refreshBtn.classList.toggle('is-loading', isLoading);
        els.refreshBtn.setAttribute('aria-busy', isLoading ? 'true' : 'false');
        if (els.refreshLabel) {
            els.refreshLabel.textContent = isLoading ? '正在挑选…' : '重新推荐';
        }
        if (state.data) {
            els.hero.classList.toggle('is-refreshing', isLoading);
            els.grid.classList.toggle('is-refreshing', isLoading);
        }
    }

    /* ---------- 首页主视觉 ---------- */

    function actionButton(item, actionType) {
        const meta = ACTION_META[actionType];
        const id = String(item.videoId);
        const title = titleOf(item);
        const key = actionKey(state.userId, id, actionType);
        const done = state.acted.has(key);
        const pending = state.pending.has(key);
        const stateLabel = pending ? '提交中…' : done ? meta.done : meta.label;

        return (
            '<button class="action-btn' + (done ? ' is-done' : '') + (pending ? ' is-pending' : '') + '"' +
                ' type="button" data-action="' + actionType + '"' +
                ' data-video-id="' + escapeHtml(id) + '"' +
                ' data-video-title="' + escapeHtml(title) + '"' +
                ' data-label="' + escapeHtml(meta.label) + '"' +
                ' data-label-done="' + escapeHtml(meta.done) + '"' +
                ' aria-pressed="' + (done ? 'true' : 'false') + '"' +
                ' aria-label="' + escapeHtml(stateLabel + '：' + title) + '"' +
                (done || pending ? ' disabled' : '') + '>' +
                '<svg class="icon" aria-hidden="true"><use href="#' + meta.icon + '"></use></svg>' +
                '<span data-action-label>' + escapeHtml(stateLabel) + '</span>' +
            '</button>'
        );
    }

    function renderHero(item) {
        els.hero.classList.remove('is-error', 'is-empty', 'is-refreshing');
        els.hero.setAttribute('aria-busy', 'false');

        if (!item) {
            els.hero.classList.add('is-empty');
            els.hero.innerHTML =
                '<div class="hero-empty">' +
                    '<div class="load-error-icon"><svg class="icon" aria-hidden="true"><use href="#i-spark"></use></svg></div>' +
                    '<h1>今晚的片单还没排出来</h1>' +
                    '<p>换一位观众 ID，或者稍后点「重新推荐」再试一次。</p>' +
                '</div>';
            return;
        }

        const id = escapeHtml(String(item.videoId));
        const title = escapeHtml(titleOf(item));
        const channel = channelMeta(item.recallChannel);
        const allChannels = escapeHtml(channelsLabel(item));

        els.hero.innerHTML =
            '<div class="hero-art">' +
                '<img src="' + escapeHtml(coverSrc(item)) + '" alt="' + title + ' 的封面" width="480" height="270" fetchpriority="high" decoding="async">' +
                '<span class="hero-art-label">TONIGHT\'S PICK</span>' +
            '</div>' +
            '<div class="hero-copy">' +
                '<p class="hero-eyebrow">' +
                    '<span class="hero-pick"><svg class="icon" aria-hidden="true"><use href="#i-spark"></use></svg>今晚首选</span>' +
                    '<span class="hero-channel" style="--channel-color:' + channel.color + '">' + escapeHtml(channel.label) + '</span>' +
                '</p>' +
                '<h1 class="hero-title">' + title + '</h1>' +
                '<p class="hero-meta">' +
                    '<span><svg class="icon" aria-hidden="true"><use href="#i-clock"></use></svg>' + formatClock(item.duration) + '</span>' +
                    '<span class="meta-dot" aria-hidden="true"></span>' +
                    '<span>' + escapeHtml(categoryOf(item)) + '</span>' +
                    '<span class="meta-dot" aria-hidden="true"></span>' +
                    '<span>作者 · ' + escapeHtml(authorOf(item)) + '</span>' +
                '</p>' +
                '<p class="hero-reason"><span class="hero-reason-label">为什么是它</span><span>' + escapeHtml(reasonOf(item)) + '</span></p>' +
                '<div class="hero-actions">' +
                    '<button class="btn btn-primary" type="button" data-open-detail data-video-id="' + id + '">' +
                        '<span>查看详情</span>' +
                        '<svg class="icon" aria-hidden="true"><use href="#i-arrow"></use></svg>' +
                    '</button>' +
                    actionButton(item, 5) +
                    actionButton(item, 6) +
                '</div>' +
                '<p class="hero-foot">' +
                    '<svg class="icon" aria-hidden="true"><use href="#i-info"></use></svg>' +
                    '<span>推荐分 ' + formatScore(item.score) + '</span>' +
                    '<span aria-hidden="true">·</span>' +
                    '<span>片单' + positionText(item) + '</span>' +
                    '<span aria-hidden="true">·</span>' +
                    '<span>召回来源：' + allChannels + '</span>' +
                '</p>' +
            '</div>';
    }

    /* ---------- 影片卡片 ---------- */

    function cardMarkup(item) {
        const id = escapeHtml(String(item.videoId));
        const title = escapeHtml(titleOf(item));
        const channel = channelMeta(item.recallChannel);
        const position = Number(item.position);
        const rank = Number.isFinite(position) && position > 0
            ? '<span class="rank-badge">NO.' + String(Math.round(position)).padStart(2, '0') + '</span>'
            : '';

        return (
            '<article class="video-card" aria-label="' + title + '">' +
                '<div class="card-art">' +
                    '<img src="' + escapeHtml(coverSrc(item)) + '" alt="' + title + ' 的封面" width="480" height="270" loading="lazy" decoding="async">' +
                    rank +
                    '<button class="card-play" type="button" data-play data-video-id="' + id + '" aria-label="播放预览：' + title + '">' +
                        '<svg class="icon" aria-hidden="true"><use href="#i-play"></use></svg>' +
                    '</button>' +
                    '<span class="card-channel" style="--channel-color:' + channel.color + '">' + escapeHtml(channel.label) + '</span>' +
                '</div>' +
                '<div class="card-body">' +
                    '<h3 class="card-title">' +
                        '<button class="card-title-btn" type="button" data-open-detail data-video-id="' + id + '">' + title + '</button>' +
                    '</h3>' +
                    '<p class="card-meta">' +
                        '<span><svg class="icon" aria-hidden="true"><use href="#i-clock"></use></svg>' + formatClock(item.duration) + '</span>' +
                        '<span class="meta-dot" aria-hidden="true"></span>' +
                        '<span class="card-meta-category">' + escapeHtml(categoryOf(item)) + '</span>' +
                    '</p>' +
                    '<p class="card-reason">' +
                        '<svg class="icon" aria-hidden="true"><use href="#i-spark"></use></svg>' + escapeHtml(reasonOf(item)) +
                    '</p>' +
                    '<div class="card-footer">' +
                        '<span class="card-author">' + escapeHtml(authorOf(item)) + '</span>' +
                        '<span class="card-score" title="综合推荐分">' + formatScore(item.score) + ' 分</span>' +
                    '</div>' +
                    '<div class="card-actions">' +
                        actionButton(item, 5) +
                        actionButton(item, 6) +
                        actionButton(item, 4) +
                    '</div>' +
                '</div>' +
            '</article>'
        );
    }

    /* ---------- 筛选、排序与片单 ---------- */

    function buildCategories() {
        if (!state.data) {
            return [];
        }
        const counter = new Map();
        state.data.items.forEach(function (item) {
            const name = categoryOf(item);
            counter.set(name, (counter.get(name) || 0) + 1);
        });
        return Array.from(counter.entries())
            .map(function (entry) {
                return { name: entry[0], count: entry[1] };
            })
            .sort(function (a, b) {
                return b.count - a.count || a.name.localeCompare(b.name, 'zh-CN');
            });
    }

    function chipMarkup(name, count, isActive) {
        return (
            '<button class="chip' + (isActive ? ' is-active' : '') + '"' +
                ' type="button" data-category="' + escapeHtml(name) + '"' +
                ' aria-pressed="' + (isActive ? 'true' : 'false') + '">' +
                escapeHtml(name || '全部') +
                '<span>' + count + '</span>' +
            '</button>'
        );
    }

    function renderChips() {
        if (!state.data) {
            return;
        }
        const items = state.data.items;
        const categories = buildCategories();
        const showMore = categories.length > CATEGORY_PREVIEW_LIMIT;
        let visible = categories;

        if (!state.showAllCategories && showMore) {
            visible = categories.slice(0, CATEGORY_PREVIEW_LIMIT);
            if (state.activeCategory && !visible.some(function (category) { return category.name === state.activeCategory; })) {
                const active = categories.find(function (category) { return category.name === state.activeCategory; });
                if (active) {
                    visible = visible.concat(active);
                }
            }
        }

        let html = chipMarkup('', items.length, !state.activeCategory);
        visible.forEach(function (category) {
            html += chipMarkup(category.name, category.count, state.activeCategory === category.name);
        });

        if (showMore) {
            html +=
                '<button class="chip chip-more" type="button" data-chip-toggle aria-expanded="' + (state.showAllCategories ? 'true' : 'false') + '">' +
                    (state.showAllCategories ? '收起类目' : '更多类目') +
                    '<svg class="icon" aria-hidden="true"><use href="#i-chevron"></use></svg>' +
                '</button>';
        }

        els.categoryChips.innerHTML = html;
    }

    function getFilteredSortedItems() {
        if (!state.data) {
            return [];
        }

        const tokens = state.query.trim().toLowerCase().split(/\s+/).filter(Boolean);
        const filtered = state.data.items.filter(function (item) {
            if (state.activeCategory && categoryOf(item) !== state.activeCategory) {
                return false;
            }
            if (!tokens.length) {
                return true;
            }
            const haystack = (titleOf(item) + ' ' + categoryOf(item) + ' ' + authorOf(item)).toLowerCase();
            return tokens.every(function (token) {
                return haystack.indexOf(token) !== -1;
            });
        });

        function positionOf(item) {
            const numeric = Number(item.position);
            return Number.isFinite(numeric) ? numeric : 0;
        }

        return filtered.slice().sort(function (a, b) {
            if (state.sort === 'score-desc') {
                return (Number(b.score) || 0) - (Number(a.score) || 0) || positionOf(a) - positionOf(b);
            }
            if (state.sort === 'duration-asc') {
                return (Number(a.duration) || 0) - (Number(b.duration) || 0) || positionOf(a) - positionOf(b);
            }
            if (state.sort === 'duration-desc') {
                return (Number(b.duration) || 0) - (Number(a.duration) || 0) || positionOf(a) - positionOf(b);
            }
            return positionOf(a) - positionOf(b);
        });
    }

    function updateSummary() {
        if (!state.data) {
            return;
        }
        const total = state.data.items.length;
        const filtered = getFilteredSortedItems();
        const conditions = [];

        if (state.query) {
            conditions.push('关键词「' + state.query + '」');
        }
        if (state.activeCategory) {
            conditions.push('类目「' + state.activeCategory + '」');
        }

        let summary = '共 ' + total + ' 部推荐';
        if (conditions.length) {
            summary += ' · 筛选出 ' + filtered.length + ' 部（' + conditions.join(' + ') + '）';
        }
        if (state.sort !== 'recommended') {
            summary += ' · ' + SORT_LABELS[state.sort];
        }
        els.resultSummary.textContent = summary;
        els.clearFilters.hidden = !hasActiveFilters();
    }

    function renderGrid() {
        if (!state.data) {
            return;
        }
        const allItems = state.data.items;
        const items = getFilteredSortedItems();
        els.grid.setAttribute('aria-busy', 'false');

        if (!items.length) {
            els.grid.hidden = true;
            els.grid.innerHTML = '';
            els.emptyState.hidden = false;

            if (!allItems.length) {
                els.emptyTitle.textContent = '这一轮片单还是空的';
                els.emptyText.textContent = '换一位观众，或者点击「重新推荐」再试一次。';
                els.emptyClearBtn.hidden = true;
            } else {
                els.emptyTitle.textContent = '没有找到匹配的影片';
                els.emptyText.textContent = '换个关键词，或者清除筛选，看看全部推荐。';
                els.emptyClearBtn.hidden = false;
            }
            return;
        }

        els.emptyState.hidden = true;
        els.grid.hidden = false;
        els.grid.innerHTML = items.map(cardMarkup).join('');
    }

    function renderLoadedState() {
        const data = state.data;
        renderHero(data.items[0] || null);
        renderSidebar(data);
        renderChips();
        renderGrid();
        updateSummary();
    }

    /* ---------- 推荐解释侧栏 ---------- */

    function renderChannelRows(trace) {
        if (!Array.isArray(trace) || !trace.length) {
            return '<p>本次响应没有附带召回明细，可能走了兜底路径。</p>';
        }

        return trace.map(function (entry) {
            const rawChannel = typeof entry.channel === 'string' ? entry.channel : '';
            const meta = channelMeta(rawChannel);
            const rawStatus = typeof entry.status === 'string' && entry.status ? entry.status : 'unknown';
            const statusLabel = CHANNEL_STATUS[rawStatus] || '未知状态';
            const quota = Math.max(0, Number(entry.quota) || 0);
            const selected = Math.max(0, Number(entry.selected) || 0);
            const candidates = Math.max(0, Number(entry.candidates) || 0);
            const percent = quota > 0
                ? Math.max(0, Math.min(100, Math.round((selected / quota) * 100)))
                : (selected > 0 ? 100 : 0);
            let accessible = meta.label + '：入选 ' + selected + '，配额 ' + quota + '，候选 ' + candidates + '，耗时 ' + formatMs(entry.elapsedMs) + '，状态 ' + statusLabel;
            if (entry.error) {
                accessible += '，错误：' + entry.error;
            }

            return (
                '<div class="channel-row' + (rawStatus === 'ok' ? '' : ' is-degraded') + '" style="--channel-color:' + meta.color + '" title="' + escapeHtml(accessible) + '">' +
                    '<div class="channel-head">' +
                        '<span class="channel-name"><span class="channel-dot" aria-hidden="true"></span>' + escapeHtml(meta.label) + '</span>' +
                        '<span class="channel-count"><strong>' + selected + '</strong> / ' + quota + ' 入选</span>' +
                    '</div>' +
                    '<div class="channel-bar" role="img" aria-label="' + escapeHtml(meta.label + '已入选 ' + selected + ' 条，配额 ' + quota + ' 条') + '">' +
                        '<span style="width:' + percent + '%"></span>' +
                    '</div>' +
                    '<div class="channel-detail">' +
                        '<span>候选 ' + candidates + '</span>' +
                        '<span>' + formatMs(entry.elapsedMs) + '</span>' +
                        '<span class="channel-status">' + escapeHtml(statusLabel) + '</span>' +
                    '</div>' +
                '</div>'
            );
        }).join('');
    }

    function renderSidebar(data) {
        const trace = Array.isArray(data.channelTrace) ? data.channelTrace : [];
        els.explainSummary.classList.remove('is-loading');
        els.channelList.innerHTML = renderChannelRows(trace);

        if (data.fallback) {
            els.explainSummary.textContent = '个性化召回这次没有给出片单，系统改用全站热门补位，共 ' + data.count + ' 部。';
            els.fallbackReasonText.textContent = fallbackReasonText(data.fallbackReason);
            els.fallbackReasonText.title = data.fallbackReason ? '兜底原因：' + data.fallbackReason : '';
            els.fallbackNotice.hidden = false;
        } else {
            els.fallbackNotice.hidden = true;
            els.fallbackReasonText.textContent = '';
            els.fallbackReasonText.removeAttribute('title');
            if (trace.length) {
                const okCount = trace.filter(function (entry) { return entry.status === 'ok'; }).length;
                const candidates = trace.reduce(function (sum, entry) { return sum + (Number(entry.candidates) || 0); }, 0);
                const selected = trace.reduce(function (sum, entry) { return sum + (Number(entry.selected) || 0); }, 0);
                els.explainSummary.textContent =
                    trace.length + ' 路召回中有 ' + okCount + ' 路正常返回，原始候选 ' + candidates + ' 条，选中 ' + selected + ' 条，' +
                    '再经过过滤、去重与多样性重排。';
            } else {
                els.explainSummary.textContent = data.count > 0
                    ? '本次返回了 ' + data.count + ' 部影片，接口没有附带召回路径明细。'
                    : '本次没有返回影片，也没有召回路径明细。';
            }
        }

        els.costMs.textContent = formatMs(data.costMs);
        els.sourceMode.textContent = data.fallback ? '全站热门兜底' : '个性化重排';
        els.requestId.textContent = data.requestId || '—';
        if (data.requestId) {
            els.requestId.title = data.requestId;
            els.copyRequestBtn.disabled = false;
        } else {
            els.requestId.removeAttribute('title');
            els.copyRequestBtn.disabled = true;
        }
    }

    /* ---------- 详情弹窗 ---------- */

    function detailMarkup(item) {
        const isRecord = Boolean(item.__isRecord);
        const id = escapeHtml(String(item.videoId));
        const title = escapeHtml(titleOf(item));
        const channel = channelMeta(item.recallChannel);
        const channels = escapeHtml(channelsLabel(item));
        const kicker = isRecord ? 'MY RECORD DETAIL · 记录详情' : 'RECOMMENDATION DETAIL · 推荐详情';
        const eyebrow = isRecord
            ? '<p class="detail-eyebrow"><svg class="icon" aria-hidden="true"><use href="#i-bookmark"></use></svg>我的记录 · 按 ID 保存</p>'
            : (
                '<p class="detail-eyebrow">' +
                    '<svg class="icon" aria-hidden="true"><use href="#i-spark"></use></svg>' +
                    escapeHtml(channel.label) + ' · ' + positionText(item) +
                '</p>'
            );
        const reasonBlock = isRecord
            ? (
                '<div class="detail-reason">' +
                    '<span>记录说明</span>' +
                    '<p>喜欢、收藏与看完是按观众 ID 保存在服务端的互动记录，刷新页面或切回这位观众后仍会恢复。</p>' +
                '</div>'
            )
            : (
                '<div class="detail-reason">' +
                    '<span>推荐理由</span>' +
                    '<p>' + escapeHtml(reasonOf(item)) + '</p>' +
                '</div>'
            );
        const facts = isRecord
            ? (
                '<dl class="detail-facts">' +
                    '<div class="detail-fact"><dt>类目</dt><dd>' + escapeHtml(categoryOf(item)) + '</dd></div>' +
                    '<div class="detail-fact"><dt>作者</dt><dd>' + escapeHtml(authorOf(item)) + '</dd></div>' +
                    '<div class="detail-fact"><dt>时长</dt><dd>' + formatClock(item.duration) + '</dd></div>' +
                    '<div class="detail-fact"><dt>状态来源</dt><dd>按 ID 保存</dd></div>' +
                '</dl>'
            )
            : (
                '<dl class="detail-facts">' +
                    '<div class="detail-fact"><dt>综合推荐分</dt><dd class="is-score">' + formatScore(item.score) + '</dd></div>' +
                    '<div class="detail-fact"><dt>类目</dt><dd>' + escapeHtml(categoryOf(item)) + '</dd></div>' +
                    '<div class="detail-fact"><dt>作者</dt><dd>' + escapeHtml(authorOf(item)) + '</dd></div>' +
                    '<div class="detail-fact"><dt>召回来源</dt><dd>' + channels + '</dd></div>' +
                '</dl>'
            );

        return (
            '<div class="modal-topbar">' +
                '<span class="modal-kicker"><svg class="icon" aria-hidden="true"><use href="#' + (isRecord ? 'i-bookmark' : 'i-spark') + '"></use></svg>' + kicker + '</span>' +
                '<button class="icon-button" type="button" data-close-dialog aria-label="' + (isRecord ? '关闭记录详情' : '关闭推荐详情') + '">' +
                    '<svg class="icon" aria-hidden="true"><use href="#i-close"></use></svg>' +
                '</button>' +
            '</div>' +
            '<div class="detail-layout">' +
                '<div class="detail-media">' +
                    '<img src="' + escapeHtml(coverSrc(item)) + '" alt="' + title + ' 的封面" width="480" height="270" decoding="async">' +
                '</div>' +
                '<div class="detail-info">' +
                    eyebrow +
                    '<h2 class="detail-title" id="detailTitle">' + title + '</h2>' +
                    '<div class="detail-meta">' +
                        '<span><svg class="icon" aria-hidden="true"><use href="#i-clock"></use></svg>' + formatClock(item.duration) + '</span>' +
                        '<span class="meta-dot" aria-hidden="true"></span>' +
                        '<span>' + escapeHtml(categoryOf(item)) + '</span>' +
                        '<span class="meta-dot" aria-hidden="true"></span>' +
                        '<span>作者 · ' + escapeHtml(authorOf(item)) + '</span>' +
                    '</div>' +
                    reasonBlock +
                    facts +
                    '<div class="detail-actions">' +
                        '<button class="btn btn-primary" type="button" data-play data-video-id="' + id + '">' +
                            '<svg class="icon" aria-hidden="true"><use href="#i-play"></use></svg>' +
                            '播放预览' +
                        '</button>' +
                        actionButton(item, 5) +
                        actionButton(item, 6) +
                        actionButton(item, 4) +
                    '</div>' +
                    '<p class="detail-note">' +
                        '<svg class="icon" aria-hidden="true"><use href="#i-info"></use></svg>' +
                        '<span>打开详情会记录一次点击行为。这里没有真实视频流，点「播放预览」只会看到模拟进度。</span>' +
                    '</p>' +
                '</div>' +
            '</div>'
        );
    }

    function openDetailDialog(videoId) {
        const item = getItemById(videoId);
        if (!item) {
            return;
        }
        if (els.recordsDialog.open) {
            els.recordsDialog.close();
        }
        if (els.playerDialog.open) {
            els.playerDialog.close();
        }
        if (els.detailDialog.open) {
            els.detailDialog.close();
        }

        els.detailContent.innerHTML = detailMarkup(item);
        els.detailDialog.showModal();
        els.detailContent.scrollTop = 0;
        syncTopLayerUi();
        void reportAction(item.videoId, 2, { showSuccess: false });
    }

    /* ---------- 模拟播放器 ---------- */

    function playerMarkup(item, duration) {
        const id = escapeHtml(String(item.videoId));
        const title = escapeHtml(titleOf(item));

        return (
            '<div class="modal-topbar player-topbar">' +
                '<span class="modal-kicker"><span class="player-status-dot" aria-hidden="true"></span>DEMO PLAYER · 模拟播放</span>' +
                '<button class="icon-button" type="button" data-close-dialog aria-label="关闭模拟播放器">' +
                    '<svg class="icon" aria-hidden="true"><use href="#i-close"></use></svg>' +
                '</button>' +
            '</div>' +
            '<div class="player-stage">' +
                '<img src="' + escapeHtml(coverSrc(item)) + '" alt="' + title + ' 的封面" width="480" height="270" decoding="async">' +
                '<div class="player-shade" aria-hidden="true"></div>' +
                '<div class="player-center">' +
                    '<div class="player-badge"><svg class="icon" aria-hidden="true"><use href="#i-play"></use></svg></div>' +
                    '<p id="playerCenterText">预览模式 · 无视频流</p>' +
                '</div>' +
                '<div class="player-caption">' +
                    '<small>NOW PLAYING · 模拟播放</small>' +
                    '<h2 id="playerTitle">' + title + '</h2>' +
                '</div>' +
            '</div>' +
            '<div class="player-controls">' +
                '<button class="player-toggle" type="button" data-player-toggle aria-label="暂停模拟播放">' +
                    '<svg class="icon" aria-hidden="true"><use href="#i-play"></use></svg>' +
                '</button>' +
                '<span class="player-time" id="playerCurrent">00:00</span>' +
                '<div class="player-progress" role="progressbar" aria-label="模拟播放进度" aria-valuemin="0" aria-valuemax="' + duration + '" aria-valuenow="0">' +
                    '<span class="player-progress-fill" id="playerProgressFill" style="width:0%"></span>' +
                '</div>' +
                '<span class="player-total">' + formatClock(duration) + '</span>' +
                '<span class="player-demo-tag">DEMO</span>' +
            '</div>' +
            '<p class="player-note">' +
                '<svg class="icon" aria-hidden="true"><use href="#i-info"></use></svg>' +
                '<span>这不是真的视频播放器：这里只会按影片时长走完进度条，用来演示「播放」和「看完」两种行为。没有画面，也没有声音。</span>' +
            '</p>'
        );
    }

    function updatePlayerProgress() {
        const current = byId('playerCurrent');
        const fill = byId('playerProgressFill');
        const progress = els.playerContent.querySelector('.player-progress');
        const centerText = byId('playerCenterText');
        const ratio = player.duration > 0 ? Math.max(0, Math.min(1, player.elapsed / player.duration)) : 0;

        if (current) {
            current.textContent = formatClock(Math.floor(player.elapsed));
        }
        if (fill) {
            fill.style.width = (ratio * 100).toFixed(2) + '%';
        }
        if (progress) {
            progress.setAttribute('aria-valuenow', String(Math.floor(player.elapsed)));
            progress.setAttribute('aria-valuemax', String(player.duration));
        }
        if (centerText) {
            if (player.elapsed >= player.duration) {
                centerText.textContent = '模拟播放完成 · 谢谢观看';
            } else if (player.playing) {
                centerText.textContent = '预览模式 · 无视频流';
            } else {
                centerText.textContent = '已暂停 · 点击播放继续';
            }
        }
    }

    function updatePlayerToggle() {
        const toggle = els.playerContent.querySelector('[data-player-toggle]');
        if (!toggle) {
            return;
        }
        const ended = player.elapsed >= player.duration;
        if (player.playing) {
            toggle.innerHTML = '<span class="pause-bars" aria-hidden="true"><span></span><span></span></span>';
            toggle.setAttribute('aria-label', '暂停模拟播放');
        } else {
            toggle.innerHTML = '<svg class="icon" aria-hidden="true"><use href="#i-play"></use></svg>';
            toggle.setAttribute('aria-label', ended ? '重新播放' : '继续模拟播放');
        }
    }

    function stopPlayerTimer() {
        if (player.timer !== null) {
            window.clearInterval(player.timer);
            player.timer = null;
        }
    }

    function tickPlayer() {
        if (!player.playing || !player.videoId) {
            return;
        }
        const now = window.performance.now();
        const delta = (now - player.lastTick) / 1000;
        player.lastTick = now;
        player.elapsed = Math.min(player.duration, player.elapsed + Math.max(0, delta));
        updatePlayerProgress();

        if (player.elapsed >= player.duration) {
            player.playing = false;
            stopPlayerTimer();
            updatePlayerToggle();
            const finishedId = player.videoId;
            void reportAction(finishedId, 4, { showSuccess: true });
        }
    }

    function resumePlayerTimer() {
        stopPlayerTimer();
        player.playing = true;
        player.lastTick = window.performance.now();
        player.timer = window.setInterval(tickPlayer, 250);
        updatePlayerToggle();
        updatePlayerProgress();
    }

    function togglePlayer() {
        if (!player.videoId || !els.playerDialog.open) {
            return;
        }
        if (player.playing) {
            player.elapsed = Math.min(player.duration, player.elapsed + (window.performance.now() - player.lastTick) / 1000);
            player.playing = false;
            stopPlayerTimer();
            updatePlayerToggle();
            updatePlayerProgress();
            return;
        }
        if (player.elapsed >= player.duration) {
            player.elapsed = 0;
            updatePlayerProgress();
        }
        resumePlayerTimer();
    }

    function openPlayer(videoId) {
        const item = getItemById(videoId);
        if (!item) {
            return;
        }
        if (els.recordsDialog.open) {
            els.recordsDialog.close();
        }
        if (els.detailDialog.open) {
            els.detailDialog.close();
        }
        if (els.playerDialog.open) {
            els.playerDialog.close();
        }
        stopPlayerTimer();

        player.videoId = item.videoId;
        player.duration = Math.max(1, Math.ceil(Number(item.duration) || 60));
        player.elapsed = 0;
        player.playing = false;

        els.playerContent.innerHTML = playerMarkup(item, player.duration);
        els.playerDialog.showModal();
        els.playerContent.scrollTop = 0;
        syncTopLayerUi();
        resumePlayerTimer();

        void reportAction(item.videoId, 3, { showSuccess: true });
    }

    function resetPlayerIfClosed() {
        if (els.playerDialog.open) {
            return;
        }
        stopPlayerTimer();
        player.videoId = null;
        player.duration = 1;
        player.elapsed = 0;
        player.playing = false;
        els.playerContent.innerHTML = '';
    }

    /* ---------- 数据加载 ---------- */

    async function loadHealth() {
        try {
            const response = await fetch(API.health, {
                method: 'GET',
                headers: { Accept: 'application/json' },
                cache: 'no-store'
            });
            if (!response.ok) {
                throw new Error('HTTP ' + response.status);
            }
            const health = await response.json();
            const parts = [];
            if (Number.isFinite(Number(health.videos))) {
                parts.push('片库 <strong>' + formatInteger(health.videos) + '</strong> 部');
            }
            if (Number.isFinite(Number(health.users))) {
                parts.push('观众 <strong>' + formatInteger(health.users) + '</strong> 位');
            }
            if (Number.isFinite(Number(health.actions))) {
                parts.push('行为 <strong>' + formatInteger(health.actions) + '</strong> 条');
            }
            if (health.storage) {
                const storageLabel = health.storage === 'h2-mem'
                    ? 'H2 内存库'
                    : health.storage === 'h2-file' ? 'H2 文件库' : String(health.storage);
                parts.push('存储 <strong>' + escapeHtml(storageLabel) + '</strong>');
            }
            if (health.status && health.status !== 'UP') {
                parts.unshift('状态 <strong>' + escapeHtml(health.status) + '</strong>');
            }
            if (!parts.length) {
                throw new Error('empty health response');
            }
            els.healthStats.innerHTML = parts.join('<span aria-hidden="true"> · </span>');
            els.healthStats.title = health.clockIso ? '数据时钟：' + health.clockIso : '';
        } catch (error) {
            els.healthStats.textContent = '片库信息暂时不可用';
            els.healthStats.removeAttribute('title');
        }
    }

    async function requestRecommendations(signal) {
        const params = new URLSearchParams({
            userId: state.userId,
            scene: 'home',
            device: 'web',
            count: String(REQUEST_COUNT)
        });
        const response = await fetch(API.recommend + '?' + params.toString(), {
            method: 'GET',
            headers: { Accept: 'application/json' },
            cache: 'no-store',
            signal: signal
        });

        let body = null;
        try {
            body = await response.json();
        } catch (error) {
            body = null;
        }

        if (!response.ok) {
            const message = body && typeof body.message === 'string'
                ? body.message
                : body && typeof body.detail === 'string' ? body.detail : '';
            throw new Error(message || '推荐接口返回 HTTP ' + response.status);
        }
        if (!body || !Array.isArray(body.items)) {
            throw new Error('推荐接口返回格式不符合预期。');
        }
        return body;
    }

    async function requestActionState(userId, signal) {
        const response = await fetch(API.actionState + '?userId=' + encodeURIComponent(userId), {
            method: 'GET',
            headers: { Accept: 'application/json' },
            cache: 'no-store',
            signal: signal
        });

        let body = null;
        try {
            body = await response.json();
        } catch (error) {
            body = null;
        }

        if (!response.ok) {
            const message = body && typeof body.message === 'string'
                ? body.message
                : body && typeof body.detail === 'string' ? body.detail : '';
            throw new Error(message || '记录状态接口返回 HTTP ' + response.status);
        }
        if (!body || !Array.isArray(body.items)) {
            throw new Error('记录状态接口返回格式不符合预期。');
        }
        return body;
    }

    function applyUserActionState(userId, data) {
        const target = String(userId);
        Array.from(state.acted).forEach(function (key) {
            const parts = key.split(':');
            if (parts.length === 3 && parts[0] === target && isPositiveAction(parts[2])) {
                state.acted.delete(key);
            }
        });

        state.userActions = data.items.filter(function (raw) {
            return raw && raw.videoId != null;
        }).map(function (raw) {
            const actionTypes = Array.from(new Set(
                (Array.isArray(raw.actionTypes) ? raw.actionTypes : [])
                    .map(Number)
                    .filter(isPositiveAction)
            )).sort(function (a, b) {
                return a - b;
            });
            actionTypes.forEach(function (actionType) {
                state.acted.add(actionKey(userId, raw.videoId, actionType));
            });
            return Object.assign({}, raw, { actionTypes: actionTypes, __isRecord: true });
        });
    }

    function mergeLocalUserAction(item, actionType, updatedAt) {
        const numericType = Number(actionType);
        if (!isPositiveAction(numericType)) {
            return;
        }
        const targetId = String(item.videoId);
        const existing = state.userActions.find(function (record) {
            return String(record.videoId) === targetId;
        }) || null;
        const types = existing && Array.isArray(existing.actionTypes)
            ? existing.actionTypes.map(Number).filter(isPositiveAction)
            : [];
        if (types.indexOf(numericType) === -1) {
            types.push(numericType);
        }
        types.sort(function (a, b) {
            return a - b;
        });
        const record = Object.assign({}, existing || {}, {
            videoId: item.videoId,
            title: titleOf(item),
            coverUrl: coverSrc(item),
            duration: Number(item.duration) || 0,
            categoryName: categoryOf(item),
            authorName: authorOf(item),
            actionTypes: Array.from(new Set(types)),
            lastActionTime: Number(updatedAt) > 0 ? Number(updatedAt) : Math.floor(Date.now() / 1000),
            __isRecord: true
        });
        state.userActions = [record].concat(state.userActions.filter(function (entry) {
            return String(entry.videoId) !== targetId;
        }));
    }

    async function loadActionState() {
        const userId = state.userId;
        const seq = ++state.actionSeq;
        if (state.actionController) {
            state.actionController.abort();
        }
        const controller = new AbortController();
        state.actionController = controller;
        state.actionLoading = true;
        state.actionError = '';
        renderRecordsButton();
        if (els.recordsDialog.open) {
            renderRecordsDialog();
        }

        try {
            const data = await requestActionState(userId, controller.signal);
            if (seq !== state.actionSeq || userId !== state.userId) {
                return;
            }
            state.actionLoading = false;
            if (state.actionController === controller) {
                state.actionController = null;
            }
            applyUserActionState(userId, data);
            syncActionButtons();
            renderRecordsButton();
            if (els.recordsDialog.open) {
                renderRecordsDialog();
            }
        } catch (error) {
            if (error && error.name === 'AbortError') {
                return;
            }
            if (seq !== state.actionSeq || userId !== state.userId) {
                return;
            }
            state.actionLoading = false;
            if (state.actionController === controller) {
                state.actionController = null;
            }
            state.actionError = error && error.message ? error.message : '请稍后再试。';
            renderRecordsButton();
            if (els.recordsDialog.open) {
                renderRecordsDialog();
            }
            if (state.data && !els.recordsDialog.open) {
                showToast('互动记录暂时没能读取', 'error', state.actionError);
            }
        }
    }

    async function loadRecommendations(options) {
        const resetFilters = Boolean(options && options.resetFilters);
        const seq = ++state.requestSeq;

        if (state.requestController) {
            state.requestController.abort();
        }
        const controller = new AbortController();
        state.requestController = controller;
        state.loading = true;

        if (resetFilters) {
            clearFilterState();
            state.data = null;
        }
        if (!state.data) {
            renderLoadingState();
        }
        setLoadingChrome(true);

        try {
            const data = await requestRecommendations(controller.signal);
            if (seq !== state.requestSeq) {
                return;
            }
            state.loading = false;
            setLoadingChrome(false);
            state.data = data;
            if (state.activeCategory && !data.items.some(function (item) {
                return categoryOf(item) === state.activeCategory;
            })) {
                state.activeCategory = '';
            }
            if (!data.items.length) {
                state.activeCategory = '';
            }
            renderLoadedState();
        } catch (error) {
            if (error && error.name === 'AbortError') {
                return;
            }
            if (seq !== state.requestSeq) {
                return;
            }
            state.loading = false;
            setLoadingChrome(false);

            if (state.data) {
                showToast('这次刷新没成功', 'error', error && error.message ? error.message : '请稍后再试。');
            } else {
                renderLoadError(error && error.message ? error.message : '请确认后端服务已经启动，然后再试一次。');
            }
        }
    }

    function renderLoadError(message) {
        els.hero.className = 'hero is-error';
        els.hero.setAttribute('aria-busy', 'false');
        els.hero.innerHTML =
            '<div class="load-error">' +
                '<div class="load-error-icon"><svg class="icon" aria-hidden="true"><use href="#i-warning"></use></svg></div>' +
                '<h1>推荐片单暂时没端上来</h1>' +
                '<p>' + escapeHtml(message) + '</p>' +
                '<button class="btn btn-primary" type="button" data-retry>' +
                    '<svg class="icon" aria-hidden="true"><use href="#i-refresh"></use></svg>' +
                    '<span>重新加载</span>' +
                '</button>' +
            '</div>';

        els.grid.hidden = true;
        els.grid.innerHTML = '';
        els.grid.setAttribute('aria-busy', 'false');
        els.emptyState.hidden = true;
        els.categoryChips.innerHTML = '';
        els.resultSummary.textContent = '加载失败，请重试';
        els.clearFilters.hidden = true;

        els.explainSummary.textContent = '推荐接口暂时不可用，所以这里还没有召回明细。';
        els.explainSummary.classList.remove('is-loading');
        els.fallbackNotice.hidden = true;
        els.channelList.innerHTML = '';
        els.costMs.textContent = '—';
        els.sourceMode.textContent = '—';
        els.requestId.textContent = '—';
        els.requestId.removeAttribute('title');
        els.copyRequestBtn.disabled = true;
    }

    /* ---------- 筛选交互 ---------- */

    function clearFilterState() {
        state.activeCategory = '';
        state.query = '';
        state.sort = 'recommended';
        state.showAllCategories = false;
        if (els.searchInput) {
            els.searchInput.value = '';
        }
        if (els.sortSelect) {
            els.sortSelect.value = 'recommended';
        }
    }

    function clearAllFilters() {
        clearFilterState();
        if (state.data) {
            renderChips();
            renderGrid();
            updateSummary();
        }
        els.searchInput.focus();
    }

    function applySearchFromInput() {
        const value = els.searchInput.value.trim();
        if (value === state.query) {
            return;
        }
        state.query = value;
        if (state.data) {
            renderGrid();
            updateSummary();
        }
    }

    /* ---------- 用户行为 ---------- */

    async function reportAction(videoId, actionType, options) {
        const config = options || {};
        const meta = ACTION_META[actionType];
        const item = getItemById(videoId);
        if (!meta || !item) {
            return false;
        }

        const userId = state.userId;
        const key = actionKey(userId, item.videoId, actionType);
        if (state.acted.has(key) || state.pending.has(key)) {
            return false;
        }

        state.pending.add(key);
        syncActionButtons(item.videoId);

        const payload = {
            userId: toJsonUserId(userId),
            videoId: item.videoId,
            actionType: actionType,
            scene: 'home',
            device: 'web'
        };
        if (state.data && state.data.requestId) {
            payload.requestId = state.data.requestId;
        }

        try {
            const response = await fetch(API.action, {
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json',
                    Accept: 'application/json'
                },
                body: JSON.stringify(payload)
            });

            let body = null;
            try {
                body = await response.json();
            } catch (error) {
                body = null;
            }

            if (!response.ok || !body || body.accepted !== true) {
                const message = body && typeof body.message === 'string'
                    ? body.message
                    : body && typeof body.detail === 'string' ? body.detail : '';
                throw new Error(message || '行为接口返回 HTTP ' + response.status);
            }

            state.acted.add(key);
            state.pending.delete(key);
            if (isPositiveAction(actionType) && userId === state.userId) {
                mergeLocalUserAction(item, actionType, body && body.createTime);
                renderRecordsButton();
                void loadActionState();
            }
            syncActionButtons(item.videoId);

            if (config.showSuccess !== false) {
                showToast('已记录「' + meta.label + '」', 'success', config.successDetail || meta.successDetail);
            }
            return true;
        } catch (error) {
            state.pending.delete(key);
            syncActionButtons(item.videoId);
            showToast('「' + meta.label + '」没有记录成功', 'error', error && error.message ? error.message : '请稍后再试。');
            return false;
        }
    }

    function syncActionButtons(videoId) {
        const hasTarget = videoId !== undefined && videoId !== null;
        const targetId = hasTarget ? String(videoId) : '';
        document.querySelectorAll('.action-btn[data-action]').forEach(function (button) {
            const buttonVideoId = button.dataset.videoId || '';
            if (hasTarget && buttonVideoId !== targetId) {
                return;
            }
            const actionType = Number(button.dataset.action);
            const meta = ACTION_META[actionType];
            if (!meta) {
                return;
            }
            const key = actionKey(state.userId, buttonVideoId, actionType);
            const done = state.acted.has(key);
            const pending = state.pending.has(key);
            const stateLabel = pending ? '提交中…' : done ? meta.done : meta.label;

            button.classList.toggle('is-done', done);
            button.classList.toggle('is-pending', pending);
            button.disabled = done || pending;
            button.setAttribute('aria-pressed', done ? 'true' : 'false');

            const label = button.querySelector('[data-action-label]');
            if (label) {
                label.textContent = stateLabel;
            }
            const title = button.dataset.videoTitle || '';
            button.setAttribute('aria-label', title ? stateLabel + '：' + title : stateLabel);
        });
    }

    /* ---------- 复制请求编号 ---------- */

    async function copyText(text) {
        if (navigator.clipboard && window.isSecureContext) {
            await navigator.clipboard.writeText(text);
            return;
        }
        const textarea = document.createElement('textarea');
        textarea.value = text;
        textarea.setAttribute('readonly', '');
        textarea.style.position = 'fixed';
        textarea.style.top = '-1000px';
        textarea.style.opacity = '0';
        document.body.appendChild(textarea);
        textarea.select();
        let copied = false;
        try {
            copied = document.execCommand('copy');
        } finally {
            textarea.remove();
        }
        if (!copied) {
            throw new Error('copy command was rejected');
        }
    }

    async function copyRequestId() {
        const requestId = state.data && state.data.requestId;
        if (!requestId) {
            return;
        }
        try {
            await copyText(requestId);
            showToast('请求编号已复制', 'success', requestId);
        } catch (error) {
            showToast('复制失败', 'error', '请手动选中请求编号后复制。');
        }
    }

    /* ---------- 用户切换 ---------- */

    function setUserInvalid(isInvalid) {
        els.userIdInput.classList.toggle('is-invalid', isInvalid);
        if (isInvalid) {
            els.userIdInput.setAttribute('aria-invalid', 'true');
        } else {
            els.userIdInput.removeAttribute('aria-invalid');
        }
    }

    function updateUrlUserId(userId) {
        const url = new URL(window.location.href);
        url.searchParams.set('userId', userId);
        window.history.replaceState(null, '', url.pathname + url.search + url.hash);
    }

    function handleUserSubmit(event) {
        event.preventDefault();
        const normalized = normalizeUserId(els.userIdInput.value);
        if (!normalized) {
            setUserInvalid(true);
            showToast('观众 ID 格式不对', 'error', '请输入正整数，最多 16 位数字，例如 1。');
            els.userIdInput.focus();
            return;
        }

        setUserInvalid(false);
        els.userIdInput.value = normalized;

        if (normalized === state.userId) {
            if (!state.data && !state.loading) {
                loadRecommendations({ resetFilters: true });
                loadActionState();
            } else if (state.loading) {
                showToast('正在为观众 #' + normalized + ' 准备片单', 'success', '稍等片刻，结果马上回来。');
            } else {
                showToast('当前已是观众 #' + normalized, 'success', '点「重新推荐」可以换一批结果。');
            }
            return;
        }

        state.userId = normalized;
        state.acted.clear();
        state.pending.clear();
        state.userActions = [];
        state.actionError = '';
        state.actionLoading = false;
        updateUrlUserId(normalized);
        renderRecordsButton();
        loadRecommendations({ resetFilters: true });
        loadActionState();
    }

    /* ---------- 弹窗事件 ---------- */

    function setupDialogs() {
        [els.detailDialog, els.playerDialog, els.recordsDialog].forEach(function (dialog) {
            dialog.addEventListener('click', function (event) {
                if (event.target === dialog) {
                    dialog.close();
                }
            });
            dialog.addEventListener('close', function () {
                if (dialog === els.playerDialog) {
                    resetPlayerIfClosed();
                }
                syncTopLayerUi();
            });
        });
    }

    /* ---------- 事件绑定 ---------- */

    function bindEvents() {
        els.refreshBtn.addEventListener('click', function () {
            if (state.loading) {
                return;
            }
            loadRecommendations();
        });

        els.recordsBtn.addEventListener('click', openRecordsDialog);
        els.userForm.addEventListener('submit', handleUserSubmit);
        els.userIdInput.addEventListener('input', function () {
            if (els.userIdInput.classList.contains('is-invalid')) {
                setUserInvalid(false);
            }
        });

        els.categoryChips.addEventListener('click', function (event) {
            const target = event.target instanceof Element ? event.target : null;
            if (!target) {
                return;
            }
            const toggle = target.closest('[data-chip-toggle]');
            if (toggle) {
                state.showAllCategories = !state.showAllCategories;
                renderChips();
                const nextToggle = els.categoryChips.querySelector('[data-chip-toggle]');
                if (nextToggle) {
                    nextToggle.focus();
                }
                return;
            }
            const chip = target.closest('[data-category]');
            if (chip) {
                state.activeCategory = chip.dataset.category || '';
                renderChips();
                renderGrid();
                updateSummary();
                const nextChip = Array.from(els.categoryChips.querySelectorAll('[data-category]')).find(function (button) {
                    return (button.dataset.category || '') === state.activeCategory;
                });
                if (nextChip) {
                    nextChip.focus();
                }
            }
        });

        let isComposing = false;
        els.searchInput.addEventListener('compositionstart', function () {
            isComposing = true;
        });
        els.searchInput.addEventListener('compositionend', function () {
            isComposing = false;
            applySearchFromInput();
        });
        els.searchInput.addEventListener('input', function () {
            if (!isComposing) {
                applySearchFromInput();
            }
        });

        els.sortSelect.addEventListener('change', function () {
            state.sort = els.sortSelect.value;
            if (state.data) {
                renderGrid();
                updateSummary();
            }
        });

        els.clearFilters.addEventListener('click', clearAllFilters);
        els.copyRequestBtn.addEventListener('click', function () {
            void copyRequestId();
        });

        document.addEventListener('click', function (event) {
            const target = event.target instanceof Element ? event.target : null;
            if (!target) {
                return;
            }

            const closeButton = target.closest('[data-close-dialog]');
            if (closeButton) {
                const dialog = closeButton.closest('dialog');
                if (dialog && dialog.open) {
                    dialog.close();
                }
                return;
            }

            const openDetailButton = target.closest('[data-open-detail]');
            if (openDetailButton) {
                openDetailDialog(openDetailButton.dataset.videoId);
                return;
            }

            const playButton = target.closest('[data-play]');
            if (playButton) {
                openPlayer(playButton.dataset.videoId);
                return;
            }

            const actionButtonEl = target.closest('[data-action]');
            if (actionButtonEl) {
                if (!actionButtonEl.disabled) {
                    void reportAction(actionButtonEl.dataset.videoId, Number(actionButtonEl.dataset.action), { showSuccess: true });
                }
                return;
            }

            const togglePlayerButton = target.closest('[data-player-toggle]');
            if (togglePlayerButton) {
                togglePlayer();
                return;
            }

            const recordsRetryButton = target.closest('[data-records-retry]');
            if (recordsRetryButton) {
                void loadActionState();
                return;
            }

            const retryButton = target.closest('[data-retry]');
            if (retryButton) {
                loadRecommendations();
                return;
            }

            const clearButton = target.closest('[data-clear-filters]');
            if (clearButton) {
                clearAllFilters();
                return;
            }
        });
    }

    function init() {
        cacheElements();
        state.userId = readUserIdFromLocation();
        els.userIdInput.value = state.userId;
        bindEvents();
        setupDialogs();
        syncTopLayerUi();
        void loadHealth();
        void loadRecommendations();
        void loadActionState();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
