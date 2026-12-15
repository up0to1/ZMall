-- hm-social. The verified order line is already unique (035).
ALTER TABLE `comment`
  ADD COLUMN follow_up VARCHAR(1024) NULL,
  ADD COLUMN follow_up_time DATETIME NULL;
