-- 秒杀补偿：仅当库存 key 存在时回补 Redis 库存 + 移除一人一单去重
-- （防止库存 key 已过期/丢失时凭空 INCR 出无 TTL 的 "1" 幽灵库存，阻断 ensureStock 回源重建）
-- KEYS[1] = seckill:stock:{voucherId}
-- KEYS[2] = seckill:user:{voucherId}
-- ARGV[1] = userId
-- 调用方必须先抢占 seckill:compensated:* 标记，保证同一请求只回补一次。
if (redis.call('exists', KEYS[1]) == 1) then
  redis.call('incr', KEYS[1])
end
redis.call('srem', KEYS[2], ARGV[1])
return 1
