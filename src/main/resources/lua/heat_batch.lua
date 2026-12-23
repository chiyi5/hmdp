-- 批量获取热度分：合并多次 ZSCORE 为一次往返
-- KEYS[1] = 热度 ZSet shop:heat:{typeId}
-- ARGV[1..n] = shopId 列表
-- 返回值: 与入参同序的热度分数组（无则为 0）
local zsetKey = KEYS[1]
local result = {}
for i = 1, #ARGV do
  local score = redis.call('zscore', zsetKey, ARGV[i])
  if score == false then
    result[i] = 0
  else
    result[i] = score
  end
end
return result
