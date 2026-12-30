package com.springboot.intellrecipe.recipe.vector;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 轻量中文文本向量化（无外部依赖，确定性、可离线）。
 *
 * <p>为什么不用在线 Embedding API：DeepSeek 只提供对话模型、不提供 embedding 接口；
 * 引入 bge 之类本地模型会把 3.6GB 的单机内存撑爆。这里用「字符 n-gram 特征哈希 + 领域词典同义扩展」：
 * <ul>
 *   <li>字符 unigram / bigram 捕捉字面相似（"猪肉炒豆芽" ↔ "豆芽炒肉"）；</li>
 *   <li>词典把口味/菜系/健康目标扩成一组相关词（"辣" → 麻辣/香辣/川菜/小米辣/豆瓣酱），
 *       让"偏辣"的用户偏好能匹配到带辣的菜；</li>
 *   <li>哈希到 256 维后 L2 归一化，相似度用余弦。</li>
 * </ul>
 * 以后要换成语义模型，只需替换 {@link #embed(String)} 的实现并把维度调大。
 */
@Component
public class EmbeddingService {

    public static final int DIM = 256;

    /** 触发词 → 扩展词（同义词/关联标签）。扩展词统一加前缀 L 参与哈希，避免和字面 bigram 混淆。 */
    private static final Map<String, String[]> LEXICON = new LinkedHashMap<String, String[]>();

    static {
        LEXICON.put("辣", new String[]{"辣", "麻辣", "香辣", "川菜", "湘菜", "小米辣", "干辣椒", "豆瓣酱", "花椒"});
        LEXICON.put("清淡", new String[]{"清淡", "清炒", "白灼", "凉拌", "清蒸", "少油", "低脂", "蔬菜", "原味"});
        LEXICON.put("鲜", new String[]{"鲜", "鲜香", "鲜美", "虾仁", "菌菇", "香菇", "高汤"});
        LEXICON.put("酸", new String[]{"酸", "酸辣", "香醋", "凉拌", "番茄", "开胃"});
        LEXICON.put("甜", new String[]{"甜", "糖醋", "红烧", "白砂糖", "香甜"});
        LEXICON.put("香", new String[]{"香", "香煎", "爆炒", "蒜香", "葱香", "培根"});
        LEXICON.put("川菜", new String[]{"川菜", "麻辣", "辣", "家常菜", "豆瓣酱", "花椒", "下饭"});
        LEXICON.put("粤菜", new String[]{"粤菜", "清淡", "鲜", "白灼", "清蒸"});
        LEXICON.put("家常菜", new String[]{"家常菜", "炒", "家常", "下饭", "快手"});
        LEXICON.put("西餐", new String[]{"西餐", "培根", "黄油", "煎", "奶油"});
        LEXICON.put("减脂", new String[]{"减脂", "低卡", "低脂", "高蛋白", "清淡", "蔬菜", "饱腹", "少油", "控制热量"});
        LEXICON.put("减肥", new String[]{"减脂", "低卡", "低脂", "高蛋白", "清淡", "蔬菜", "饱腹", "少油", "控制热量"});
        LEXICON.put("增肌", new String[]{"增肌", "高蛋白", "牛肉", "鸡蛋", "虾仁", "鸡胸", "蛋白质"});
        LEXICON.put("控糖", new String[]{"控糖", "低血糖", "粗粮", "少糖", "清淡"});
        LEXICON.put("早餐", new String[]{"早餐", "鸡蛋", "挂面", "蛋炒饭", "快手", "元气"});
        LEXICON.put("晚餐", new String[]{"晚餐", "清淡", "少油", "蔬菜"});
        LEXICON.put("猪肉", new String[]{"猪肉", "五花肉", "肉丝", "肉片", "炒肉"});
        LEXICON.put("豆腐", new String[]{"豆腐", "豆制品", "北豆腐", "烧豆腐"});
        LEXICON.put("鸡蛋", new String[]{"鸡蛋", "蛋", "炒蛋", "煎蛋"});
        LEXICON.put("牛肉", new String[]{"牛肉", "牛腩", "炖牛肉"});
        LEXICON.put("虾", new String[]{"虾", "虾仁", "海鲜", "白灼"});
        LEXICON.put("素食", new String[]{"素食", "蔬菜", "豆腐", "菌菇", "清淡"});
        LEXICON.put("高蛋白", new String[]{"高蛋白", "鸡蛋", "虾仁", "牛肉", "瘦肉", "豆腐"});
    }

    /**
     * 文本 → 256 维单位向量（特征哈希）。
     */
    public float[] embed(String text) {
        float[] v = new float[DIM];
        if (text == null || text.isEmpty()) {
            return v;
        }
        String raw = text.trim();
        String norm = raw.replaceAll("[\\s\\p{Punct}，。、；：（）【】！？·\\-—]+", "");
        if (norm.isEmpty()) {
            return v;
        }
        // 1. 字符 unigram（权重 0.5）+ bigram（权重 1.0）
        for (int i = 0; i < norm.length(); i++) {
            add(v, "u:" + norm.charAt(i), 0.5f);
            if (i + 1 < norm.length()) {
                add(v, "b:" + norm.substring(i, i + 2), 1.0f);
            }
        }
        // 2. 词典同义扩展（权重 1.6，让"偏好语义"能压过单纯字面）
        for (Map.Entry<String, String[]> e : LEXICON.entrySet()) {
            if (raw.contains(e.getKey())) {
                for (String ext : e.getValue()) {
                    add(v, "L:" + ext, 1.6f);
                }
            }
        }
        // 3. L2 归一化
        double sum = 0;
        for (float x : v) sum += x * x;
        if (sum > 0) {
            float inv = (float) (1.0 / Math.sqrt(sum));
            for (int i = 0; i < DIM; i++) v[i] *= inv;
        }
        return v;
    }

    /** 余弦相似度（入参已归一化时即点积） */
    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return 0;
        double dot = 0;
        for (int i = 0; i < a.length; i++) dot += a[i] * b[i];
        return dot;
    }

    /** 特征哈希：FNV-1a 32 位 → 下标 + 符号位（避免只加不减导致向量偏正） */
    private static void add(float[] v, String token, float weight) {
        int h = 0x811c9dc5;
        for (int i = 0; i < token.length(); i++) {
            h ^= token.charAt(i);
            h *= 0x01000193;
        }
        int idx = (h & 0x7fffffff) % DIM;
        float sign = ((h >>> 8) & 1) == 0 ? 1f : -1f;
        v[idx] += sign * weight;
    }
}
