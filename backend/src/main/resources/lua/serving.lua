-- The one global status everyone polls. Same answer for every user, so the edge caches it.
-- KEYS[1] q:serving, KEYS[2] soldout, KEYS[3] paused, KEYS[4] stock, KEYS[5] q:rate,
-- KEYS[6] stats, KEYS[7] q:seq
-- Returns {serving, soldOut, paused, stock (-1 if missing), admitRate, seq}
redis.call('HINCRBY', KEYS[6], 'serving_hits', 1)
return {
  tonumber(redis.call('GET', KEYS[1]) or '0'),
  redis.call('EXISTS', KEYS[2]),
  redis.call('EXISTS', KEYS[3]),
  tonumber(redis.call('GET', KEYS[4]) or '-1'),
  tonumber(redis.call('GET', KEYS[5]) or '0'),
  tonumber(redis.call('GET', KEYS[7]) or '0')
}
