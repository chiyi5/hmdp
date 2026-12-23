-- 秒杀下单原子脚本：库存扣减 + 一人一单去重
-- KEYS[1] = 库存key   seckill:stock:{voucherId}
-- KEYS[2] = 用户去重set seckill:user:{voucherId}
-- ARGV[1] = userId
-- 返回值: 0 成功；-1 库存不存在；-2 库存不足；-3 重复下单
local stockKey = KEYS[1]
local userKey = KEYS[2]
local userId = ARGV[1]

if (redis.call('exists', stockKey) == 0) then
  return -1
end

local stock = tonumber(redis.call('get', stockKey))
if (stock <= 0) then
  return -2
end

if (redis.call('sismember', userKey, userId) == 1) then
  return -3
end

redis.call('decrby', stockKey, 1)
redis.call('sadd', userKey, userId)
return 0
