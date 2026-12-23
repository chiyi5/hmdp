package com.hmdp.internal.rag;

import com.hmdp.mq.constant.MqConstants;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.payload.ContentChangedEvent;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 内容变更事件生产（M5-11）。
 *
 * 写入主流程只发异步事件，不等待索引完成：索引失败由消费者重试与死信兜底，
 * 不能因为向量库不可用而让“改店铺/发博客”失败。
 */
@Slf4j
@Component
public class ContentChangePublisher {

    public static final String OP_UPSERT = "UPSERT";
    public static final String OP_DELETE = "DELETE";

    @Resource
    private MessageProducer messageProducer;

    public void shopChanged(Long shopId) {
        publish(InternalRagService.DOC_SHOP, shopId, OP_UPSERT);
    }

    public void blogChanged(Long blogId) {
        publish(InternalRagService.DOC_BLOG, blogId, OP_UPSERT);
    }

    public void publish(String docType, Long sourceId, String op) {
        if (docType == null || sourceId == null || sourceId <= 0) {
            log.warn("内容变更事件参数不完整 docType={} sourceId={}", docType, sourceId);
            return;
        }
        String normalizedOp = OP_DELETE.equalsIgnoreCase(op) ? OP_DELETE : OP_UPSERT;
        ContentChangedEvent payload = new ContentChangedEvent(docType, sourceId, normalizedOp);
        EventEnvelope<ContentChangedEvent> event = EventEnvelope.of(
                EventType.CONTENT_CHANGED, "hmdp-java", null, payload);
        messageProducer.sendAsync(
                MqConstants.Topics.CONTENT_CHANGE,
                tag(docType),
                docType + ":" + sourceId,
                event
        ).whenComplete((outcome, error) -> {
            if (error != null || outcome == null || !outcome.isOk()) {
                log.warn("内容变更事件发送失败 docType={} sourceId={} op={} outcome={} error={}",
                        docType, sourceId, normalizedOp, outcome,
                        error == null ? null : error.getClass().getSimpleName());
            }
        });
    }

    private String tag(String docType) {
        switch (docType) {
            case InternalRagService.DOC_SHOP:
                return MqConstants.Tags.SHOP_CHANGED;
            case InternalRagService.DOC_BLOG:
                return MqConstants.Tags.BLOG_CHANGED;
            case InternalRagService.DOC_COMMENT:
                return MqConstants.Tags.COMMENT_CHANGED;
            default:
                return MqConstants.Tags.SHOP_CHANGED;
        }
    }
}
