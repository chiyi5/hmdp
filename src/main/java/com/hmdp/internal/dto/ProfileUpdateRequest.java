package com.hmdp.internal.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import javax.validation.constraints.NotEmpty;
import javax.validation.constraints.Size;
import java.util.List;

/** 用户明确表达偏好的写入请求（M6-04 / PUT /internal/agent/profile）。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProfileUpdateRequest {

    @NotEmpty(message = "tags 不能为空")
    @Size(max = 8, message = "单次最多更新 8 个偏好标签")
    private List<String> tags;

    @Size(max = 200, message = "evidence 最长 200 字")
    private String evidence;
}
