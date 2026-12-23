package com.hmdp.internal.auth;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 内部工具接口所需 scope。
 * 未标注的内部接口默认拒绝（fail-closed），避免新增接口忘记授权。
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequireScope {

    String value();
}
