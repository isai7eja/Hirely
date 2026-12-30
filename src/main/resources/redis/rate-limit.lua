-- Token bucket. KEYS[1] = bucket key; ARGV[1] = capacity, ARGV[2] = window in ms (the time to refill a full bucket).
-- Returns {allowed (1|0), retryAfterMs}. Uses Redis's clock so app instances cannot disagree about time.
local t = redis.call('TIME')
local now = t[1] * 1000 + math.floor(t[2] / 1000)
local capacity = tonumber(ARGV[1])
local windowMs = tonumber(ARGV[2])
local rate = capacity / windowMs                      -- tokens per millisecond

local b = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(b[1])
local ts = tonumber(b[2])
if tokens == nil then
  tokens = capacity
  ts = now
end
tokens = math.min(capacity, tokens + math.max(0, now - ts) * rate)

local allowed = 0
local retryMs = 0
if tokens >= 1 then
  tokens = tokens - 1
  allowed = 1
else
  retryMs = math.ceil((1 - tokens) / rate)
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
redis.call('PEXPIRE', KEYS[1], windowMs + 1000)      -- after a full window the bucket is full again, so the key is redundant
return {allowed, retryMs}
