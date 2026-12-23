package com.hmdp.mq.support;

/** 消息序列化/反序列化异常，统一在消费基座中映射为 RECONSUME_LATER。 */
public class MqSerializationException extends RuntimeException {

    public MqSerializationException(String message, Throwable cause) {
        super(message, cause);
    }
}
