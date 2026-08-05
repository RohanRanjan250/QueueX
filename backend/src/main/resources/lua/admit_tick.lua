-- Admission controller step. Runs at most once per second for the whole cluster,
-- however many instances call it, because the guard key holds the last tick second.
-- KEYS[1] stock:{s}, KEYS[2] holds:{s}, KEYS[3] q:serving:{s}, KEYS[4] q:seq:{s},
-- KEYS[5] q:admitted:{s}, KEYS[6] soldout:{s}, KEYS[7] paused:{s}, KEYS[8] q:ticks:{s},
-- KEYS[9] q:tickcount:{s}, KEYS[10] q:tickclaims:{s}, KEYS[11] q:rate:{s},
-- KEYS[12] q:tickguard:{s}, KEYS[13] sale:{s}
-- ARGV[1] max admits per second, ARGV[2] over-admit factor, ARGV[3] claim window seconds
-- Returns {code, admitted, serving}
--   1 ticked, 0 already ticked this second, 2 sold out, -3 NOT_READY, -4 PAUSED

local function now_ms()
  local t = redis.call('TIME')
  return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
end

if redis.call('EXISTS', KEYS[7]) == 1 then return {-4, 0, 0} end
local now = now_ms()
local sec = math.floor(now / 1000)
local serving = tonumber(redis.call('GET', KEYS[3]) or '0')
if tonumber(redis.call('GET', KEYS[12]) or '0') >= sec then return {0, 0, serving} end
redis.call('SET', KEYS[12], string.format('%d', sec), 'EX', 60)

local stockRaw = redis.call('GET', KEYS[1])
if not stockRaw then return {-3, 0, serving} end
local stock = tonumber(stockRaw)
local holds = redis.call('ZCARD', KEYS[2])

if stock <= 0 and holds == 0 then
  if redis.call('SET', KEYS[6], '1', 'NX') then
    redis.call('HSET', KEYS[13], 'soldout_at_ms', string.format('%d', now))
  end
  redis.call('SET', KEYS[11], '0')
  return {2, 0, serving}
end

-- purchase tokens that expired unused no longer reserve headroom
redis.call('ZREMRANGEBYSCORE', KEYS[5], '-inf', now)
local outstanding = redis.call('ZCARD', KEYS[5])

-- positions admitted recently but not yet claimed still count; older ones are abandoned
local window = tonumber(ARGV[3])
local unclaimed = 0
local ticks = redis.call('ZRANGE', KEYS[8], 0, -1)
for _, m in ipairs(ticks) do
  if tonumber(m) < sec - window then
    redis.call('ZREM', KEYS[8], m)
    redis.call('HDEL', KEYS[9], m)
    redis.call('HDEL', KEYS[10], m)
  else
    local c = tonumber(redis.call('HGET', KEYS[9], m) or '0')
    local cl = tonumber(redis.call('HGET', KEYS[10], m) or '0')
    if c > cl then unclaimed = unclaimed + (c - cl) end
  end
end

local seq = tonumber(redis.call('GET', KEYS[4]) or '0')
local headroom = math.ceil(stock * tonumber(ARGV[2])) - outstanding - unclaimed
local admit = math.min(tonumber(ARGV[1]), headroom, seq - serving)
if admit < 0 then admit = 0 end
if admit > 0 then
  serving = redis.call('INCRBY', KEYS[3], admit)
  local m = string.format('%d', sec)
  redis.call('ZADD', KEYS[8], serving, m)
  redis.call('HSET', KEYS[9], m, admit)
end
redis.call('SET', KEYS[11], string.format('%d', admit))
return {1, admit, serving}
