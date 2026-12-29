-- KEYS[1] = rt:tok:{hash}; ARGV[1] = now (epoch millis)
-- Returns {status, usedAt, type, id, email, family, iat, famExp}
-- status: MISSING | OK (first use, now marked used) | USED (already used earlier, at usedAt)
if redis.call('EXISTS', KEYS[1]) == 0 then
  return {'MISSING'}
end
local f = redis.call('HMGET', KEYS[1], 'type', 'id', 'email', 'family', 'iat', 'famExp', 'usedAt')
if f[7] then
  return {'USED', f[7], f[1], f[2], f[3], f[4], f[5], f[6]}
end
redis.call('HSET', KEYS[1], 'usedAt', ARGV[1])
return {'OK', ARGV[1], f[1], f[2], f[3], f[4], f[5], f[6]}
