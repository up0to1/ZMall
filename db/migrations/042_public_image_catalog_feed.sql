CREATE TABLE IF NOT EXISTS public_image_catalog_head (
    singleton TINYINT NOT NULL PRIMARY KEY,
    epoch CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL,
    CHECK (singleton = 1 AND revision >= 0)
) ENGINE=InnoDB;

INSERT IGNORE INTO public_image_catalog_head VALUES (1, UUID(), 0);

CREATE TABLE IF NOT EXISTS public_image_catalog_change (
    item_id BIGINT NOT NULL PRIMARY KEY,
    revision BIGINT NOT NULL UNIQUE
) ENGINE=InnoDB;

DELIMITER $$
CREATE TRIGGER IF NOT EXISTS public_image_catalog_insert
AFTER INSERT ON item FOR EACH ROW
BEGIN
    DECLARE watermark BIGINT;
    IF NEW.status = 1 THEN
        UPDATE public_image_catalog_head SET revision = revision + 1 WHERE singleton = 1;
        SELECT revision INTO watermark FROM public_image_catalog_head WHERE singleton = 1;
        INSERT INTO public_image_catalog_change (item_id, revision) VALUES (NEW.id, watermark)
        ON DUPLICATE KEY UPDATE revision = watermark;
    END IF;
END$$

CREATE TRIGGER IF NOT EXISTS public_image_catalog_update
AFTER UPDATE ON item FOR EACH ROW
BEGIN
    DECLARE watermark BIGINT;
    IF OLD.id <> NEW.id AND OLD.status = 1 THEN
        UPDATE public_image_catalog_head SET revision = revision + 1 WHERE singleton = 1;
        SELECT revision INTO watermark FROM public_image_catalog_head WHERE singleton = 1;
        INSERT INTO public_image_catalog_change (item_id, revision) VALUES (OLD.id, watermark)
        ON DUPLICATE KEY UPDATE revision = watermark;
    END IF;
    IF (NEW.status = 1 OR (OLD.id = NEW.id AND OLD.status = 1)) AND
       (OLD.id <> NEW.id OR NOT (OLD.status <=> NEW.status) OR NOT (BINARY OLD.image <=> BINARY NEW.image)
        OR NOT (BINARY OLD.name <=> BINARY NEW.name) OR NOT (OLD.creater <=> NEW.creater)
        OR NOT (OLD.item_type <=> NEW.item_type)) THEN
        UPDATE public_image_catalog_head SET revision = revision + 1 WHERE singleton = 1;
        SELECT revision INTO watermark FROM public_image_catalog_head WHERE singleton = 1;
        INSERT INTO public_image_catalog_change (item_id, revision) VALUES (NEW.id, watermark)
        ON DUPLICATE KEY UPDATE revision = watermark;
    END IF;
END$$

CREATE TRIGGER IF NOT EXISTS public_image_catalog_delete
AFTER DELETE ON item FOR EACH ROW
BEGIN
    DECLARE watermark BIGINT;
    IF OLD.status = 1 THEN
        UPDATE public_image_catalog_head SET revision = revision + 1 WHERE singleton = 1;
        SELECT revision INTO watermark FROM public_image_catalog_head WHERE singleton = 1;
        INSERT INTO public_image_catalog_change (item_id, revision) VALUES (OLD.id, watermark)
        ON DUPLICATE KEY UPDATE revision = watermark;
    END IF;
END$$
DELIMITER ;
