-- 点赞/收藏切换原子脚本：判断 -> 更新SET -> 更新计数器
-- KEYS[1] = 点赞用户集合 blog:liked:{blogId}
-- KEYS[2] = 点赞计数器   blog:liked:count:{blogId}
-- ARGV[1] = userId
-- 返回值: 1 表示点赞(+1)；-1 表示取消点赞(-1)
local likedKey = KEYS[1]
local countKey = KEYS[2]
local userId = ARGV[1]

if (redis.call('sismember', likedKey, userId) == 1) then
  redis.call('srem', likedKey, userId)
  redis.call('decr', countKey)
  return -1
else
  redis.call('sadd', likedKey, userId)
  redis.call('incr', countKey)
  return 1
end
