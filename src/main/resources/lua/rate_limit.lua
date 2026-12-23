-- 简易令牌桶限流：每单位时间(1s)放 limit 个令牌，桶容量 capacity
-- KEYS[1] = 限流 key（按 IP）
-- ARGV[1] = limit      每秒许可令牌数
-- ARGV[2] = capacity   桶容量
-- ARGV[3] = now_ms     当前毫秒时间戳
-- 返回值: 1 放行；0 拒绝
--
-- 注意：ts 只在“真正补充令牌”时推进。若每次请求都把 ts 覆盖成 now，
-- 连续流量下 elapsed 永远不足 1 秒，令牌永远不会补充（M2 压测发现的 bug）。

local key = KEYS[1]
local limit = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2])
local now = tonumber(ARGV[3])

local bucket = redis.call('HMGET', key, 'tokens', 'ts')
local tokens = tonumber(bucket[1]) or capacity
local lastTs = tonumber(bucket[2]) or now

local elapsed = now - lastTs
if elapsed >= 1000 then
  local units = math.floor(elapsed / 1000)
  tokens = math.min(capacity, tokens + units * limit)
  lastTs = lastTs + units * 1000
end

local allowed = 0
if tokens >= 1 then
  tokens = tokens - 1
  allowed = 1
end

redis.call('HMSET', key, 'tokens', tokens, 'ts', lastTs)
redis.call('PEXPIRE', key, 10000)

return allowed
