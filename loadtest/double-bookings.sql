-- After a load test: active bookings that overlap another active booking on the same resource.
-- Expect 0 rows.
SELECT a.resource_item_id, a.start_time, a.end_time, count(*) AS bookings
FROM reservations a
JOIN reservations b
  ON a.resource_item_id = b.resource_item_id
 AND a.id <> b.id
 AND a.start_time < b.end_time AND a.end_time > b.start_time
WHERE a.status IN ('PENDING', 'CONFIRMED')
  AND b.status IN ('PENDING', 'CONFIRMED')
  AND a.deleted_at IS NULL AND b.deleted_at IS NULL
GROUP BY a.resource_item_id, a.start_time, a.end_time;
