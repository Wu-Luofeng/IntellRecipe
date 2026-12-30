package com.springboot.intellrecipe.item.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.springboot.intellrecipe.common.entity.Ingredient;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface IngredientMapper extends BaseMapper<Ingredient> {

    /**
     * 逻辑删除：{@code deleted = 1}，同时把 {@code seq_no} 置 NULL 让出序号位。
     *
     * <p>
     * <b>为什么从物理删除改成逻辑删除</b>：增量同步靠 {@code update_time} 变化发现数据。
     * 物理删除后这行在表里就不存在了，{@code update_time} 无从谈起，增量查询永远看不到它，
     * ES 里就会永久残留一个"搜得到、点不开"的幽灵文档。
     * 改成逻辑删除后，UPDATE 会触发 {@code ON UPDATE CURRENT_TIMESTAMP} 刷新时间，
     * 增量查询能捞到这条记录，看到 {@code deleted = 1} 就去 ES 删掉。
     * </p>
     *
     * <p>
     * <b>为什么 seq_no 要置 NULL</b>：{@code seq_no} 上有唯一索引（UNI），
     * 而"删除后重排"要把后面的记录整体减 1 来填补空缺。如果被删记录还占着自己的号，
     * 减 1 之后必然和它撞号。置 NULL 让它退出这个序列（MySQL 的唯一索引允许多个 NULL），
     * 重排就能安全进行，前端看到的序号依然连续不跳号。
     * </p>
     *
     * @return 影响行数；0 表示记录不存在或已是删除状态
     */
    @Update("UPDATE ingredient SET deleted = 1, seq_no = NULL WHERE id = #{id} AND deleted = 0")
    int logicalDeleteById(@Param("id") Long id);

    /**
     * 获取当前最大序列号（只看未删除的记录，软删除的 seq_no 已是 NULL）
     */
    @Select("SELECT COALESCE(MAX(seq_no), 0) FROM ingredient WHERE deleted = 0")
    Integer getMaxSeqNo();

    /**
     * 删除后重排序列号：将 seq_no > #{deletedSeqNo} 的<b>未删除</b>记录全部减 1，填补空缺。
     * <p>
     * {@code AND deleted = 0} 不能省：已删除记录的 seq_no 是 NULL，
     * 虽然 {@code NULL > x} 恒为 false 不会被误改，但显式写明意图更安全——
     * 万一以后有人把置 NULL 的逻辑改成"保留原号"，这条 SQL 就会把已删记录一起挪动。
     */
    @Update("UPDATE ingredient SET seq_no = seq_no - 1 WHERE seq_no > #{deletedSeqNo} AND deleted = 0")
    int shiftSeqNoAfterDelete(@Param("deletedSeqNo") Integer deletedSeqNo);

    /**
     * 获取指定 id 的 seq_no（物理删除前调用）
     */
    @Select("SELECT seq_no FROM ingredient WHERE id = #{id}")
    Integer getSeqNoById(@Param("id") Long id);

    // ==================== 全文检索（ES 降级方案） ====================
    //
    // 为什么不用 LIKE '%x%'：前导通配符使 B+ 树索引彻底失效，只能全表扫描，
    // 数据量一大就是 O(n) 扫描，且无法按相关度排序。
    // 改用 MySQL ngram 全文索引：走倒排索引，并用 MATCH ... AGAINST 的相关度评分排序。
    //
    // 注意事项：
    //  1. 索引必须声明 WITH PARSER ngram（默认 parser 按空格分词，对中文完全无效）
    //     建索引语句见 docker/mysql/init/migration/20260917_ingredient_fulltext.sql
    //  2. deleted = 0 需手写（这里没走 MyBatis-Plus 的逻辑删除拦截器）
    //  3. #{q} 是预编译参数，不存在 SQL 注入；但 BOOLEAN MODE 的操作符由应用层清洗
    //     （见 MysqlFullTextSearchStrategy#toBooleanModeQuery）

    /**
     * ngram 全文检索，按相关度评分倒序返回。
     *
     * @param q     BOOLEAN MODE 查询串（如 {@code +番茄 +茄炒 +炒蛋}）
     * @param limit 返回条数
     */
    @Select("SELECT id, name, image, description, nutrition_value, calories_per100g, " +
            "       MATCH(name, description) AGAINST(#{q} IN BOOLEAN MODE) AS score " +
            "FROM ingredient " +
            "WHERE deleted = 0 " +
            "  AND MATCH(name, description) AGAINST(#{q} IN BOOLEAN MODE) " +
            "ORDER BY score DESC " +
            "LIMIT #{limit}")
    List<Ingredient> searchByFullText(@Param("q") String q, @Param("limit") int limit);

    /**
     * 单字 / 短词兜底检索。
     * <p>
     * 原因：ngram_token_size=2 时，索引里最小的 token 是 2 个字，
     * 单字关键词（"米"、"菜"）无法命中全文索引，只能退回 LIKE。
     * 单字检索语义简单，用 LIKE 可接受，且这类输入占比很低。
     */
    @Select("SELECT id, name, image, description, nutrition_value, calories_per100g " +
            "FROM ingredient " +
            "WHERE deleted = 0 " +
            "  AND (name LIKE CONCAT('%', #{kw}, '%') OR description LIKE CONCAT('%', #{kw}, '%')) " +
            "LIMIT #{limit}")
    List<Ingredient> searchByLike(@Param("kw") String kw, @Param("limit") int limit);

    // ==================== ES 同步的变更探测 ====================
    //
    // EsSyncTask 每 10 秒触发一次同步。如果每次都无条件全量 saveAll，
    // 即使数据一个字节都没变，ES 也会给每条记录写入新版本、把旧版本标记为删除。
    // Lucene 段不可变，标记删除的文档要等后台 merge 才会真正回收，
    // 期间一直占着磁盘和内存。
    //
    // 实测代价：52 条数据 × 每 10 秒一次 ≈ 每天 45 万次写入，
    // 三天堆出 135 万条墓碑文档，索引膨胀到 206MB（真实数据只有 52 条）。
    //
    // 解决思路：先用一条聚合 SQL 算出全表"变更指纹"，指纹没变就直接返回，
    // 一次 ES 写入都不发生。代价只是一条聚合查询 —— 52 行的表上耗时微秒级，
    // 远比写 ES 便宜，因此可以保留 10 秒的高频探测来维持"热加载"体验。

    /**
     * 计算全表变更指纹：对每条记录的 {@code id + update_time} 取 CRC32，再做位异或聚合。
     * <p>
     * 只要发生新增、修改或删除，结果必然改变：
     * <ul>
     *   <li>新增 / 修改 → 多出一条记录或 update_time 变化 → 异或结果变</li>
     *   <li>逻辑删除 → 本质是 UPDATE，会刷新 update_time → 异或结果变</li>
     *   <li>物理删除 → 少一条记录 → 异或结果变</li>
     * </ul>
     * 没有任何变更时结果稳定不变。
     * <p>
     * 用 {@code BIT_XOR} 而非 {@code SUM}：不存在溢出问题，且对行顺序不敏感。
     *
     * @return 变更指纹；表为空时返回 0
     */
    @Select("SELECT COALESCE(BIT_XOR(CRC32(CONCAT(id, '-', IFNULL(update_time, '')))), 0) " +
            "FROM ingredient")
    Long selectChangeFingerprint();

    // ==================== ES 增量同步的拉取 ====================

    /**
     * 拉取 {@code update_time >= since} 的记录，即"上一次同步之后发生变化的行"。
     *
     * <p>
     * <b>为什么用 {@code >=} 而不是 {@code >}</b>：{@code update_time} 是秒级精度的 datetime。
     * 假设 16:00:00 这一秒内有 3 条被改，同步完把水位线推到 {@code 16:00:00}。
     * 下一轮若用 {@code > 16:00:00} 找，这一秒内后来的变更就全部漏掉了。
     * 用 {@code >=} 会让边界那一秒的数据重复拉一次，代价只是重复写一遍 ES（同 id 幂等覆盖），
     * 换来的是"绝不漏"。宁可重，不可漏。
     * </p>
     *
     * <p>
     * <b>为什么用原生 {@code @Select} 而不是 LambdaQueryWrapper</b>：实体的 {@code deleted}
     * 字段标了 {@code @TableLogic}，MyBatis-Plus 会给它自动生成的 SQL 附加
     * {@code AND deleted = 0}。但增量同步<b>必须能看到 {@code deleted = 1} 的记录</b>——
     * 否则删除动作永远不会被同步到 ES。原生 SQL 不经过逻辑删除拦截器，正好满足这个需求。
     * </p>
     *
     * <p>
     * <b>为什么按 {@code update_time, id} 双列排序</b>：同一秒内多条变更时，
     * 单靠 update_time 无法确定稳定顺序。加上 id 让结果可复现，也为将来
     * "用 (update_time, id) 复合游标分批拉取"留好了口子。
     * </p>
     *
     * @param since 水位线（上一次成功同步到的最大 update_time）
     */
    @Select("SELECT id, name, image, description, nutrition_value, calories_per100g, " +
            "       seq_no, create_time, update_time, deleted " +
            "FROM ingredient " +
            "WHERE update_time >= #{since} " +
            "ORDER BY update_time, id")
    List<Ingredient> selectChangedSince(@Param("since") LocalDateTime since);

    /**
     * 全表最大 update_time，<b>不过滤 deleted</b>。
     * <p>
     * 全量同步完成后用它初始化水位线。必须包含已删除的记录，
     * 否则水位线会落在"最后一条存活记录"的时间上，而那些被删记录
     * （update_time 更晚）会在下一轮增量里被重复拉取。
     *
     * @return 表为空时返回 null
     */
    @Select("SELECT MAX(update_time) FROM ingredient")
    LocalDateTime selectMaxUpdateTime();
}
