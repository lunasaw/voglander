package io.github.lunasaw.voglander.web.exception;

import com.alibaba.fastjson2.JSONException;

/** 仅在将请求内的 JSON 字符串转换为查询条件时标记，存储和下游解析错误不暴露原文。 */
public final class RequestJsonException extends JSONException {
    public RequestJsonException(JSONException failure) {
        super(failure.getMessage(), failure);
    }
}
