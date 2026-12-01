"""Synthetic accounts and three catalog rows for empty development databases only."""
import bcrypt


def seed(cursor, env):
    for user_id, name, role, key in ((900000001, 'demo_buyer', 1, 'DEMO_BUYER_PASSWORD'),
                                     (900000002, 'demo_merchant', 2, 'DEMO_MERCHANT_PASSWORD')):
        password = bcrypt.hashpw(env[key].encode(), bcrypt.gensalt()).decode()
        cursor.execute('INSERT IGNORE INTO `hm-user`.`user` '
                       '(id,username,password,create_time,update_time,status,balance,role) '
                       'VALUES (%s,%s,%s,NOW(),NOW(),1,100000,%s)', (user_id, name, password, role))
    cursor.execute('INSERT IGNORE INTO `hm-user`.address '
                   '(id,user_id,province,city,town,street,contact,is_default) '
                   "VALUES (900000001,900000001,'演示省','演示市','演示区','仅供本机演示，无真实收件信息','演示用户',1)")
    for item_id, category, title, price in ((900000001, '上衣', '演示白色上衣', 9900),
                                           (900000002, '裤子', '演示休闲长裤', 15900),
                                           (900000003, '外套', '演示轻薄外套', 22900)):
        image = f'/uploads/demo-catalog/{item_id}.svg'
        cursor.execute('INSERT IGNORE INTO `hm-item`.category (id,name,parent_id,level,sort) VALUES (%s,%s,0,1,0)',
                       (item_id, category))
        cursor.execute('INSERT IGNORE INTO `hm-item`.item '
                       '(id,name,price,stock,category,category_id,brand,status,creater,target_gender,image,main_images,description) '
                       "VALUES (%s,%s,%s,100,%s,%s,'ZMall Demo',1,900000002,'unisex',%s,JSON_ARRAY(%s),'合成演示商品；请自行上传商品图后测试 AI')",
                       (item_id, title, price, category, item_id, image, image))
        for sku_id, size, sku_price, stock, default in (
                (item_id, 'M', price, 60, 1), (item_id + 10, 'L', price + 1000, 40, 0)):
            cursor.execute('INSERT IGNORE INTO `hm-item`.sku '
                           '(id,spu_id,sku_code,name,price,stock,is_default,status,spec_json,image) '
                           "VALUES (%s,%s,%s,%s,%s,%s,%s,1,JSON_OBJECT('尺码',%s),%s)",
                           (sku_id, item_id, f'DEMO-{item_id}-{size}', size, sku_price, stock, default, size, image))
        cursor.execute('INSERT IGNORE INTO `hm-item`.item_detail_cache_state (item_id,version_token) '
                       "SELECT id,UUID() FROM `hm-item`.item WHERE id=%s AND creater=900000002 AND brand='ZMall Demo'",
                       (item_id,))
