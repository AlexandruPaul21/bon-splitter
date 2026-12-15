-- V7 left AMOUNT items whose discount is folded into the price (PRICE) with their
-- allocations still adding up to the gross amount, while the split calculator expects
-- them to add up to the net price (amount − discount). Rescale those allocations down
-- to the net price — largest remainder keeps every cent conserved and member IDs break
-- the ties deterministically — touching only rows that still show the legacy shape
-- (allocations summing exactly to the gross amount with a discount marked).
WITH scaled AS (
    SELECT a.item_id AS item_id,
           a.member_id AS member_id,
           (a.value * (ri.amount - ri.discount)) / ri.amount AS base,
           ROW_NUMBER() OVER (
               PARTITION BY a.item_id
               ORDER BY (a.value * (ri.amount - ri.discount)) % ri.amount DESC, a.member_id
           ) AS rn,
           (ri.amount - ri.discount)
             - SUM((a.value * (ri.amount - ri.discount)) / ri.amount) OVER (PARTITION BY a.item_id) AS leftover
    FROM receipt_items ri
    JOIN allocations a ON a.item_id = ri.id
    WHERE ri.discount > 0 AND ri.mode = 'AMOUNT' AND ri.discount_mode = 'PRICE' AND ri.amount > 0
      AND (SELECT SUM(a2.value) FROM allocations a2 WHERE a2.item_id = ri.id) = ri.amount
)
UPDATE allocations
SET value = (
    SELECT s.base + CASE WHEN s.rn <= s.leftover THEN 1 ELSE 0 END
    FROM scaled s
    WHERE s.item_id = allocations.item_id AND s.member_id = allocations.member_id
)
WHERE EXISTS (
    SELECT 1 FROM scaled s2
    WHERE s2.item_id = allocations.item_id AND s2.member_id = allocations.member_id
);
