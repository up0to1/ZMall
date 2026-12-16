"""Fresh, local demo only. No production schema upgrades or user imports."""
import hashlib
import os
from pathlib import Path

import bcrypt
import pymysql

from prepare import DATABASES, statements


def seed(cursor, env):
    cursor.execute("SET SESSION sql_mode = CONCAT_WS(',', NULLIF(@@sql_mode,''), 'NO_AUTO_VALUE_ON_ZERO')")
    cursor.execute("INSERT INTO `hm-user`.`user` "
                   "(id,username,password,create_time,update_time,status,balance,role) "
                   "VALUES (0,'__account_erasure__','!DISABLED!',NOW(),NOW(),0,0,1)")
    for role, kind in enumerate(('buyer', 'merchant', 'admin'), 1):
        uid = 900000000 + role
        password = bcrypt.hashpw(env[f'DEMO_{kind.upper()}_PASSWORD'].encode(), bcrypt.gensalt()).decode()
        cursor.execute("INSERT INTO `hm-user`.`user` "
                       "(id,username,password,create_time,update_time,status,balance,role) "
                       "VALUES (%s,%s,%s,NOW(),NOW(),1,100000,%s)", (uid, 'demo_' + kind, password, role))
        cursor.execute("INSERT INTO `hm-user`.user_balance_ledger "
                       "(user_id,business_key,operation_type,amount,delta,before_balance,after_balance,request_hash) "
                       "VALUES (%s,%s,'OPENING',100000,0,100000,100000,SHA2(%s,256))",
                       (uid, f'demo-opening-{uid}', f'demo-opening-{uid}'))
    cursor.execute("INSERT INTO `hm-social`.shop (id,user_id,shop_name) VALUES (900000002,900000002,'ZMall 演示店')")
    cursor.execute("INSERT INTO `hm-social`.shop_governance (merchant_id,state) VALUES (900000002,'ACTIVE')")
    cursor.execute("INSERT INTO `hm-item`.public_image_catalog_head VALUES (1,UUID(),0)")
    cursor.execute('INSERT INTO `hm-user`.address '
                   '(id,user_id,province,city,town,street,contact,is_default) '
                   "VALUES (900000001,900000001,'演示省','演示市','演示区','仅供本机演示，无真实收件信息','演示用户',1)")
    for item_id, category, title, price in ((900000001, '上衣', '演示白色上衣', 9900),
                                           (900000002, '裤子', '演示休闲长裤', 15900),
                                           (900000003, '外套', '演示轻薄外套', 22900)):
        image = f'/uploads/demo-catalog/{item_id}.svg'
        cursor.execute('INSERT INTO `hm-item`.category (id,name,parent_id,level,sort) VALUES (%s,%s,0,1,0)',
                       (item_id, category))
        cursor.execute('INSERT INTO `hm-item`.item '
                       '(id,name,price,stock,category,category_id,brand,status,creater,target_gender,image,main_images,description) '
                       "VALUES (%s,%s,%s,100,%s,%s,'ZMall Demo',1,900000002,'unisex',%s,JSON_ARRAY(%s),'合成演示商品；请自行上传商品图后测试 AI')",
                       (item_id, title, price, category, item_id, image, image))
        for sku_id, size, sku_price, stock, default in (
                (item_id, 'M', price, 60, 1), (item_id + 10, 'L', price + 1000, 40, 0)):
            cursor.execute('INSERT INTO `hm-item`.sku '
                           '(id,spu_id,sku_code,name,price,stock,is_default,status,spec_json,image) '
                           "VALUES (%s,%s,%s,%s,%s,%s,%s,1,JSON_OBJECT('尺码',%s),%s)",
                           (sku_id, item_id, f'DEMO-{item_id}-{size}', size, sku_price, stock, default, size, image))
        cursor.execute('INSERT INTO `hm-item`.item_detail_cache_state (item_id,version_token) '
                       "SELECT id,UUID() FROM `hm-item`.item WHERE id=%s AND creater=900000002 AND brand='ZMall Demo'",
                       (item_id,))
    # A cancelled sample has no payment, refund entitlement or reserved stock.
    cursor.execute("INSERT INTO `hm-trade`.`order` "
                   "(id,user_id,total_fee,payment_type,status,close_time) VALUES (900000101,900000001,9900,3,5,NOW())")
    cursor.execute("INSERT INTO `hm-trade`.order_detail "
                   "(id,order_id,item_id,sku_id,num,name,price,image,merchant_id) "
                   "SELECT 900000201,900000101,id,id,1,name,price,image,creater FROM `hm-item`.item WHERE id=900000001")
    cursor.execute("INSERT INTO nacos.users(username,password,enabled) VALUES ('nacos',%s,1)",
                   (bcrypt.hashpw(env['NACOS_PASSWORD'].encode(), bcrypt.gensalt()).decode(),))
    cursor.execute("INSERT INTO nacos.roles(username,role) VALUES ('nacos','ROLE_ADMIN')")
    for key in ('AsyncCommitting', 'RetryCommitting', 'RetryRollbacking', 'TxTimeoutCheck'):
        cursor.execute("INSERT INTO seata.distributed_lock(lock_key,lock_value,expire) VALUES (%s,' ',0)", (key,))


def initialize(connection, folder, env):
    if env.get('ZMALL_DEMO') != '1' or env.get('DEPLOY_MODE') != 'demo':
        raise ValueError('Refusing to initialize outside the demo project')
    schemas = {db: (folder / (db + '.sql')).read_text(encoding='utf-8') for db in DATABASES}
    digest = hashlib.sha256(''.join(schemas.values()).encode()).hexdigest()
    with connection.cursor() as cursor:
        cursor.execute("SELECT GET_LOCK('zmall_demo_init',30)")
        if cursor.fetchone() != (1,):
            raise RuntimeError('Concurrent demo initialization')
        cursor.execute("SELECT SCHEMA_NAME FROM information_schema.schemata "
                       "WHERE SCHEMA_NAME NOT IN ('information_schema','performance_schema','sys','mysql')")
        existing = {row[0] for row in cursor.fetchall()}
        if existing:
            if existing == set(DATABASES):
                cursor.execute("SELECT checksum FROM seata.zmall_demo_baseline WHERE version=15")
                if cursor.fetchone() == (digest,):
                    print('Demo v15 already initialized. Retaining existing data.')
                    return
            raise RuntimeError('Expected a fresh dedicated demo volume or matching demo v15')
        cursor.execute('SET FOREIGN_KEY_CHECKS=0')
        for db, sql in schemas.items():
            cursor.execute(f'CREATE DATABASE `{db}` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci')
            cursor.execute(f'USE `{db}`')
            for stmt in statements(sql):
                cursor.execute(stmt)
        cursor.execute('SET FOREIGN_KEY_CHECKS=1')
        for name, key, databases in [('zmall', 'MYSQL_PASSWORD', DATABASES[:6]),
                                     ('nacos', 'NACOS_DB_PASSWORD', ['nacos']),
                                     ('seata', 'SEATA_DB_PASSWORD', ['seata'])]:
            cursor.execute('CREATE USER %s@%s IDENTIFIED BY %s', (name, '%', env[key]))
            for db in databases:
                cursor.execute(f'GRANT ALL PRIVILEGES ON `{db}`.* TO %s@%s', (name, '%'))
        cursor.execute('CREATE TABLE seata.zmall_demo_baseline (version INT PRIMARY KEY, checksum CHAR(64) NOT NULL)')
        connection.begin()
        seed(cursor, env)
        cursor.execute('INSERT INTO seata.zmall_demo_baseline VALUES (15,%s)', (digest,))
        connection.commit()
        print('Demo v15 initialized with three roles, one shop, three products and one closed order.')


if __name__ == '__main__':
    with pymysql.connect(host='mysql', user='root', password=os.environ['MYSQL_ROOT_PASSWORD'],
                         charset='utf8mb4', autocommit=True, connect_timeout=10) as conn:
        initialize(conn, Path('/inputs/db'), os.environ)
