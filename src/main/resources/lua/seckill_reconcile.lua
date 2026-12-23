-- 对账补库存：仅当 Redis 库存仍等于对账时看到的值才增加，否则放弃
-- KEYS[1] = seckill:stock:{voucherId}
-- ARGV[1] = 对账时看到的库存
-- ARGV[2] = 要补的数量
-- 返回值: 1 已补；0 库存已变化，本轮不补
if (redis.call('get', KEYS[1]) ~= ARGV[1]) then
  return 0
end
redis.call('incrby', KEYS[1], ARGV[2])
return 1
