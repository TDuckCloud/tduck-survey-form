package com.tduck.cloud.webhook.service.task;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.ObjectUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.tduck.cloud.webhook.constant.WebhookEventConstants;
import com.tduck.cloud.webhook.entity.WebhookConfigEntity;
import com.tduck.cloud.webhook.entity.WebhookEventEntity;
import com.tduck.cloud.webhook.service.WebhookConfigService;
import com.tduck.cloud.webhook.service.WebhookEventService;
import com.tduck.cloud.webhook.service.sender.WebhookSenderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * Webhook 失败事件补偿任务
 * <p>
 * 扫描仍处于 pending / failed、尝试次数未达上限、且超过一段时间未更新的事件，重新投递。
 *
 * @author FourVisions
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WebhookEventRetryTask {

    /**
     * 扫描间隔（毫秒）
     */
    private static final long SCAN_INTERVAL_MS = 30_000L;
    /**
     * 只处理最后更新时间早于当前时间该秒数的事件，避免与首次异步发送并发
     */
    private static final long RETRY_DELAY_SECONDS = 30L;
    /**
     * 单次扫描最多处理的事件数
     */
    private static final int BATCH_SIZE = 20;

    private final WebhookEventService webhookEventService;
    private final WebhookConfigService webhookConfigService;
    private final WebhookSenderService webhookSenderService;

    @Scheduled(fixedDelay = SCAN_INTERVAL_MS, initialDelay = SCAN_INTERVAL_MS)
    public void retryFailedEvents() {
        LocalDateTime deadline = LocalDateTime.now().minusSeconds(RETRY_DELAY_SECONDS);
        List<WebhookEventEntity> events = webhookEventService.list(
                Wrappers.<WebhookEventEntity>lambdaQuery()
                        .in(WebhookEventEntity::getStatus, Arrays.asList(
                                WebhookEventConstants.WEBHOOK_EVENT_STATUS_PENDING,
                                WebhookEventConstants.WEBHOOK_EVENT_STATUS_FAILED))
                        .lt(WebhookEventEntity::getRetryTimes, WebhookEventConstants.WEBHOOK_EVENT_MAX_RETRY_TIMES)
                        .le(WebhookEventEntity::getUpdateTime, deadline)
                        .orderByAsc(WebhookEventEntity::getId)
                        .last("LIMIT " + BATCH_SIZE));
        if (CollUtil.isEmpty(events)) {
            return;
        }
        log.info("Webhook 补偿任务开始处理, 待补偿事件数: {}", events.size());
        for (WebhookEventEntity event : events) {
            WebhookConfigEntity config = webhookConfigService.getById(event.getWebhookConfigId());
            if (ObjectUtil.isNull(config) || BooleanUtil.isFalse(config.getEnabled())) {
                log.warn("Webhook 配置不存在或未启用, 标记事件为 dead, id={}, configId={}", event.getId(), event.getWebhookConfigId());
                event.setStatus(WebhookEventConstants.WEBHOOK_EVENT_STATUS_DEAD);
                event.setUpdateTime(LocalDateTime.now());
                webhookEventService.updateById(event);
                continue;
            }
            log.info("Webhook 补偿重试事件 id={}, eventType={}, 已尝试次数={}", event.getId(), event.getEventType(), event.getRetryTimes());
            webhookSenderService.sendWebhook(config, event);
            log.info("Webhook 补偿结果事件 id={}, status={}, 已尝试次数={}", event.getId(), event.getStatus(), event.getRetryTimes());
        }
    }
}
