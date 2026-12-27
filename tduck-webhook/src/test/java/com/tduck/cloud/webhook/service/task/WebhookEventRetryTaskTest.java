package com.tduck.cloud.webhook.service.task;

import com.tduck.cloud.webhook.constant.WebhookEventConstants;
import com.tduck.cloud.webhook.entity.WebhookConfigEntity;
import com.tduck.cloud.webhook.entity.WebhookEventEntity;
import com.tduck.cloud.webhook.service.WebhookConfigService;
import com.tduck.cloud.webhook.service.WebhookEventService;
import com.tduck.cloud.webhook.service.sender.WebhookSenderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * WebhookEventRetryTask 单元测试
 *
 * @author FourVisions
 */
class WebhookEventRetryTaskTest {

    private WebhookEventService webhookEventService;
    private WebhookConfigService webhookConfigService;
    private WebhookSenderService webhookSenderService;
    private WebhookEventRetryTask task;

    @BeforeEach
    void setUp() {
        webhookEventService = mock(WebhookEventService.class);
        webhookConfigService = mock(WebhookConfigService.class);
        webhookSenderService = mock(WebhookSenderService.class);
        task = new WebhookEventRetryTask(webhookEventService, webhookConfigService, webhookSenderService);
    }

    private WebhookEventEntity failedEvent() {
        WebhookEventEntity event = new WebhookEventEntity();
        event.setId(1L);
        event.setWebhookConfigId(10L);
        event.setEventType(WebhookEventConstants.WEBHOOK_EVENT_TYPE_FORM_DATA_ADD);
        event.setStatus(WebhookEventConstants.WEBHOOK_EVENT_STATUS_FAILED);
        event.setRetryTimes(3);
        return event;
    }

    private WebhookConfigEntity config(boolean enabled) {
        WebhookConfigEntity config = new WebhookConfigEntity();
        config.setId(10L);
        config.setEnabled(enabled);
        return config;
    }

    @Test
    void shouldResendEventWhenConfigEnabled() {
        WebhookEventEntity event = failedEvent();
        when(webhookEventService.list(any())).thenReturn(Collections.singletonList(event));
        when(webhookConfigService.getById(10L)).thenReturn(config(true));

        task.retryFailedEvents();

        verify(webhookSenderService, times(1)).sendWebhook(any(WebhookConfigEntity.class), eq(event));
        verify(webhookEventService, never()).updateById(any());
    }

    @Test
    void shouldMarkDeadWhenConfigDisabled() {
        WebhookEventEntity event = failedEvent();
        when(webhookEventService.list(any())).thenReturn(Collections.singletonList(event));
        when(webhookConfigService.getById(10L)).thenReturn(config(false));

        task.retryFailedEvents();

        verify(webhookSenderService, never()).sendWebhook(any(), any());
        verify(webhookEventService, times(1)).updateById(event);
        assertEquals(WebhookEventConstants.WEBHOOK_EVENT_STATUS_DEAD, event.getStatus());
        assertEquals(3, event.getRetryTimes());
    }

    @Test
    void shouldMarkDeadWhenConfigMissing() {
        WebhookEventEntity event = failedEvent();
        when(webhookEventService.list(any())).thenReturn(Collections.singletonList(event));
        when(webhookConfigService.getById(10L)).thenReturn(null);

        task.retryFailedEvents();

        verify(webhookSenderService, never()).sendWebhook(any(), any());
        verify(webhookEventService, times(1)).updateById(event);
        assertEquals(WebhookEventConstants.WEBHOOK_EVENT_STATUS_DEAD, event.getStatus());
        assertEquals(3, event.getRetryTimes());
    }

    @Test
    void shouldDoNothingWhenNoRetryableEvent() {
        when(webhookEventService.list(any())).thenReturn(Collections.emptyList());

        task.retryFailedEvents();

        verifyNoInteractions(webhookConfigService, webhookSenderService);
        verify(webhookEventService, never()).updateById(any());
    }
}
