package com.hmall.item.inventory;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hmall.common.exception.BadRequestException;
import com.hmall.item.domain.po.Sku;
import com.hmall.item.mapper.SkuMapper;
import com.hmall.item.service.impl.SkuServiceImpl;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SkuMutationGuardTest {
    private MysqlFixture fixture;
    private AnnotationConfigApplicationContext context;
    private SkuServiceImpl skus;

    @BeforeEach void setup() throws Exception {
        fixture = MysqlFixture.open(); fixture.seedLegacy(); fixture.migrate();
        fixture.execute("ALTER TABLE sku ADD sku_code VARCHAR(100),ADD name VARCHAR(100),ADD price INT,ADD image TEXT,"
                + "ADD spec_json TEXT,ADD bar_code VARCHAR(100),ADD sort INT,ADD create_time DATETIME,ADD update_time DATETIME");
        var config = new MybatisConfiguration(); config.addMapper(SkuMapper.class);
        var factory = new MybatisSqlSessionFactoryBean(); factory.setConfiguration(config); factory.setDataSource(fixture.newDataSource());
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(SkuMapper.class);
        context = new AnnotationConfigApplicationContext();
        context.registerBean(SkuMapper.class, () -> mapper); context.registerBean(SkuServiceImpl.class); context.refresh();
        skus = context.getBean(SkuServiceImpl.class);
    }

    @AfterEach void cleanup() throws Exception { if (context != null) context.close(); if (fixture != null) fixture.close(); }

    @Test void genericSkuStatusUpdateCannotBypassRevisionAndSummary() throws Exception {
        var change = new Sku(); change.setId(101L); change.setStatus(0);
        assertThrows(BadRequestException.class, () -> skus.updateById(change));
        assertEquals(1, fixture.scalar("SELECT status FROM sku WHERE id=101"));
        assertEquals(0, fixture.scalar("SELECT revision FROM sku WHERE id=101"));
    }

    @Test void genericSkuRemovalCannotBreakOriginalOrderRecovery() throws Exception {
        assertThrows(BadRequestException.class, () -> skus.removeById(101L));
        assertThrows(BadRequestException.class, () -> skus.removeByIds(Collections.singletonList(101L)));
        assertThrows(BadRequestException.class, () -> skus.removeByMap(Collections.singletonMap("id", 101L)));
        assertEquals(2, fixture.scalar("SELECT COUNT(*) FROM sku"));
    }

    @Test void wrapperAndChainCannotBlindWriteStock() throws Exception {
        assertThrows(BadRequestException.class, () -> skus.update(new UpdateWrapper<Sku>().eq("id",101L).set("stock",999)));
        assertThrows(BadRequestException.class, () -> skus.lambdaUpdate().eq(Sku::getId,101L).set(Sku::getStock,999).update());
        assertThrows(BadRequestException.class, () -> skus.update().eq("id",101L).set("stock",999).update());
        assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
    }

    @Test void everyGenericBatchAndUpsertVariantIsRejected() throws Exception {
        var row=new Sku();row.setId(101L);row.setStock(999);
        var rows=Collections.singletonList(row);
        assertAll(
                ()->assertThrows(BadRequestException.class,()->skus.save(row)),
                ()->assertThrows(BadRequestException.class,()->skus.saveBatch(rows)),
                ()->assertThrows(BadRequestException.class,()->skus.saveBatch(rows,1)),
                ()->assertThrows(BadRequestException.class,()->skus.saveOrUpdate(row)),
                ()->assertThrows(BadRequestException.class,()->skus.saveOrUpdate(row,new UpdateWrapper<Sku>().eq("id",101))),
                ()->assertThrows(BadRequestException.class,()->skus.saveOrUpdateBatch(rows)),
                ()->assertThrows(BadRequestException.class,()->skus.saveOrUpdateBatch(rows,1)),
                ()->assertThrows(BadRequestException.class,()->skus.updateBatchById(rows)),
                ()->assertThrows(BadRequestException.class,()->skus.updateBatchById(rows,1)),
                ()->assertThrows(BadRequestException.class,()->skus.update(row,new UpdateWrapper<Sku>().eq("id",101))),
                ()->assertThrows(BadRequestException.class,()->skus.remove(new UpdateWrapper<Sku>().eq("id",101))),
                ()->assertThrows(BadRequestException.class,()->skus.ktUpdate()));
        assertEquals(5,fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        assertEquals(2,fixture.scalar("SELECT COUNT(*) FROM sku"));
    }

    @Test void missingLedgerNeverPermitsGenericSkuMutation() throws Exception {
        fixture.execute("DROP TABLE connector_outbox");
        var row=new Sku();row.setId(101L);row.setStatus(0);
        assertThrows(BadRequestException.class,()->skus.updateById(row));
        assertThrows(BadRequestException.class,()->skus.lambdaUpdate().eq(Sku::getId,101L).set(Sku::getStock,8).update());
        assertEquals(5,fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        assertEquals(0,fixture.scalar("SELECT revision FROM sku WHERE id=101"));
        assertThrows(BadRequestException.class,()->skus.removeById(102L));
        assertEquals(2,fixture.scalar("SELECT COUNT(*) FROM sku"));
    }
}
