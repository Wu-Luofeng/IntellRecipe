package com.springboot.intellrecipe.item.es.document;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.elasticsearch.annotations.Document;
import org.springframework.data.elasticsearch.annotations.Field;
import org.springframework.data.elasticsearch.annotations.FieldType;
import org.springframework.data.elasticsearch.annotations.InnerField;
import org.springframework.data.elasticsearch.annotations.MultiField;

import java.math.BigDecimal;

@Data
@Document(indexName = "ingredient")
public class IngredientDoc {

    @Id
    private Long id;

    /**
     * 食材名称，支持分词搜索。
     *
     * <h3>为什么是 MultiField（主字段 + .single 子字段）</h3>
     * 主字段用 IK：索引用 ik_max_word 细切（"西红柿炒鸡蛋"→西红柿/炒鸡蛋/鸡蛋，最大化召回），
     * 查询用 ik_smart 粗切（避免查询词被过度拆分，提高精度）。
     * <p>
     * 但 IK 只切到"词"，不切到"字"。{@code ik_max_word} 把 "花生（生）" 切成 {@code [花生, 生]}，
     * 索引里根本没有 "花" 这个 token；用户搜 "花" 时 {@code ik_smart} 也切出 "花"，
     * 倒排表里查不到 → 返回 0 条。这是 IK 的固有特性（词典粒度），不是同步问题。
     * <p>
     * 解决方式是加一个 {@code standard} 分析器的子字段：standard 对中文按<b>单字</b>切分，
     * "花生（生）" → {@code [花, 生, 生]}，于是搜 "花"、"生" 都能命中。
     * 查询时主字段给高权重、子字段做低权重兜底（见 {@code EsSearchStrategy}），
     * 既保留 IK 的语义精度，又补上单字召回。
     */
    @MultiField(
            mainField = @Field(type = FieldType.Text, analyzer = "ik_max_word", searchAnalyzer = "ik_smart"),
            otherFields = @InnerField(suffix = "single", type = FieldType.Text, analyzer = "standard")
    )
    private String name;

    /**
     * 食材描述，与 name 同一套「IK 主字段 + standard 单字子字段」组合
     */
    @MultiField(
            mainField = @Field(type = FieldType.Text, analyzer = "ik_max_word", searchAnalyzer = "ik_smart"),
            otherFields = @InnerField(suffix = "single", type = FieldType.Text, analyzer = "standard")
    )
    private String description;

    /**
     * 图片地址，不分词
     */
    @Field(type = FieldType.Keyword, index = false)
    private String image;

    /**
     * 营养值文案，不分词
     */
    @Field(type = FieldType.Keyword, index = false)
    private String nutritionValue;

    /**
     * 每100g热量(千卡)，数值型，不分词
     */
    @Field(type = FieldType.Double, index = false)
    private BigDecimal caloriesPer100g;
}