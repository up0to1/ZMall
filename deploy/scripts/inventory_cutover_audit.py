"""Read-only readiness audit for switching normal-product inventory to SKU commands."""

INVENTORY_CUTOVER_QUERIES = {
    'unsettled_normal_orders_without_inventory_snapshot': """
        SELECT COUNT(DISTINCT o.id)
        FROM `hm-trade`.`order` AS o
        WHERE COALESCE(o.order_type, 1) = 1
          AND o.status IN (1, 2, 3)
          AND EXISTS (
              SELECT 1 FROM `hm-trade`.order_detail AS d WHERE d.order_id = o.id
          )
          AND NOT EXISTS (
              SELECT 1 FROM `hm-trade`.sku_order_inventory AS s WHERE s.order_id = o.id
          )
    """,
    'active_normal_items_without_enabled_sku': """
        SELECT COUNT(*)
        FROM `hm-item`.item AS i
        WHERE i.status = 1 AND i.item_type = 1
          AND NOT EXISTS (
              SELECT 1 FROM `hm-item`.sku AS s WHERE s.spu_id = i.id AND s.status = 1
          )
    """,
    'normal_item_stock_mismatches': """
        SELECT COUNT(*)
        FROM `hm-item`.item AS i
        LEFT JOIN (
            SELECT spu_id, SUM(stock) AS enabled_stock
            FROM `hm-item`.sku
            WHERE status = 1
            GROUP BY spu_id
        ) AS s ON s.spu_id = i.id
        WHERE i.item_type = 1 AND i.status IN (1, 2)
          AND COALESCE(i.stock, 0) <> COALESCE(s.enabled_stock, 0)
    """,
    'orphan_skus': """
        SELECT COUNT(*)
        FROM `hm-item`.sku AS s
        LEFT JOIN `hm-item`.item AS i ON i.id = s.spu_id
        WHERE i.id IS NULL
    """,
}

BLOCKING_FINDINGS = (
    'unsettled_normal_orders_without_inventory_snapshot',
    'active_normal_items_without_enabled_sku',
    'normal_item_stock_mismatches',
)


def collect_inventory_counts(connection):
    """Read aggregate cutover facts under one read-only consistent snapshot."""
    counts = {}
    try:
        with connection.cursor() as cursor:
            cursor.execute('SET SESSION TRANSACTION READ ONLY')
            cursor.execute('START TRANSACTION WITH CONSISTENT SNAPSHOT')
            for name, statement in INVENTORY_CUTOVER_QUERIES.items():
                cursor.execute(statement)
                row = cursor.fetchone()
                if not row or len(row) != 1:
                    raise ValueError('Inventory audit query returned an invalid count')
                value = row[0]
                if type(value) is not int or value < 0:
                    raise ValueError('Inventory audit query returned an invalid count')
                counts[name] = value
    finally:
        connection.rollback()
    return counts


def evaluate_cutover_readiness(counts):
    """Fail closed unless every required inventory migration finding is zero."""
    if not isinstance(counts, dict):
        raise ValueError('Inventory audit counts must be an object')
    for name in BLOCKING_FINDINGS:
        value = counts.get(name)
        if type(value) is not int or value < 0:
            raise ValueError('Inventory audit is missing a valid required count')
    blockers = [name for name in BLOCKING_FINDINGS if counts[name] != 0]
    return {'ready': not blockers, 'blockers': blockers}
