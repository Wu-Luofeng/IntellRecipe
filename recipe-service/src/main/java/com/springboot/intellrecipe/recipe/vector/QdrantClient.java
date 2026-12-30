package com.springboot.intellrecipe.recipe.vector;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Qdrant 向量库客户端（REST，无额外 SDK 依赖）+ 进程内降级。
 *
 * <p>设计要点：
 * <ul>
 *   <li><b>双写内存镜像</b>：每次 upsert 同时维护一份内存点集；Qdrant 连接失败时
 *       自动降级为内存暴力余弦检索（数据量只有几十条，<1ms），调用方无感知；</li>
 *   <li><b>熔断式恢复</b>：一次失败置 down，后续请求直接走内存不再等超时；
 *       {@link #ping()} / 定时探测成功后恢复 Qdrant；</li>
 *   <li>只用两个接口：创建集合 PUT /collections/{name}、写入 PUT /points、
 *       检索 POST /points/query（Qdrant >=1.10 的 Query API，兼容 v1.12 与 v1.21）。</li>
 * </ul>
 */
@Slf4j
@Component
public class QdrantClient {

    @Value("${intellrecipe.vector.qdrant-url:http://127.0.0.1:6333}")
    private String baseUrl;

    @Value("${intellrecipe.vector.qdrant-enabled:true}")
    private boolean enabled;

    @Resource
    private RestTemplate restTemplate;

    /** 内存镜像：collection → (pointId → point) */
    private final Map<String, Map<Long, MemPoint>> memory = new ConcurrentHashMap<String, Map<Long, MemPoint>>();

    private volatile boolean qdrantUp = true;
    private volatile String lastError;

    public static class MemPoint {
        public long id;
        public float[] vector;
        public JSONObject payload;
    }

    public static class Scored {
        public long id;
        public double score;
        public JSONObject payload;

        public Scored(long id, double score, JSONObject payload) {
            this.id = id;
            this.score = score;
            this.payload = payload;
        }
    }

    private String url(String path) {
        String base = baseUrl == null ? "http://127.0.0.1:6333" : baseUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + path;
    }

    public boolean isQdrantUsable() {
        return enabled && qdrantUp;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String getLastError() {
        return lastError;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    /** 探测 Qdrant 是否可用（成功则从降级态恢复） */
    public boolean ping() {
        if (!enabled) return false;
        try {
            ResponseEntity<String> resp = restTemplate.getForEntity(url("/collections"), String.class);
            if (resp.getStatusCode().is2xxSuccessful()) {
                if (!qdrantUp) {
                    log.info("[vector] Qdrant 恢复可用：{}", baseUrl);
                }
                qdrantUp = true;
                lastError = null;
                return true;
            }
        } catch (Exception e) {
            markDown(e);
        }
        return false;
    }

    private void markDown(Exception e) {
        lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
        if (qdrantUp) {
            log.warn("[vector] Qdrant 不可用，降级为内存向量检索。url={}, err={}", baseUrl, lastError);
        }
        qdrantUp = false;
    }

    private Map<Long, MemPoint> mem(String collection) {
        Map<Long, MemPoint> m = memory.get(collection);
        if (m == null) {
            m = new ConcurrentHashMap<Long, MemPoint>();
            Map<Long, MemPoint> old = ((ConcurrentHashMap<String, Map<Long, MemPoint>>) memory).putIfAbsent(collection, m);
            if (old != null) m = old;
        }
        return m;
    }

    /** 确保集合存在（维度/距离对不上时不动现有集合，交给 reindex 重建） */
    public void ensureCollection(String collection, int dim) {
        if (!enabled) return;
        try {
            restTemplate.getForEntity(url("/collections/" + collection), String.class);
            return;
        } catch (HttpClientErrorException.NotFound e) {
            // 集合不存在 → 创建
        } catch (Exception e) {
            markDown(e);
            return;
        }
        try {
            JSONObject body = new JSONObject();
            JSONObject vectors = new JSONObject();
            vectors.set("size", dim);
            vectors.set("distance", "Cosine");
            body.set("vectors", vectors);
            restTemplate.exchange(url("/collections/" + collection), HttpMethod.PUT,
                    jsonEntity(body.toString()), String.class);
            log.info("[vector] 创建 Qdrant 集合 {} (dim={}, Cosine)", collection, dim);
        } catch (Exception e) {
            markDown(e);
        }
    }

    /** 删除并重建集合（全量重建索引时用） */
    public void recreateCollection(String collection, int dim) {
        memory.remove(collection);
        if (!enabled) return;
        try {
            restTemplate.delete(url("/collections/" + collection));
        } catch (Exception ignore) {
            // 集合本来就不存在
        }
        qdrantUp = true;
        ensureCollection(collection, dim);
    }

    /** 写入/覆盖一个点（同时写 Qdrant 与内存镜像） */
    public void upsert(String collection, long id, float[] vector, Map<String, Object> payload) {
        MemPoint mp = new MemPoint();
        mp.id = id;
        mp.vector = vector;
        mp.payload = payload == null ? new JSONObject() : JSONUtil.parseObj(payload);
        mem(collection).put(id, mp);

        if (!isQdrantUsable()) return;
        try {
            JSONObject point = new JSONObject();
            point.set("id", id);
            point.set("vector", vector);
            point.set("payload", payload);
            JSONArray points = new JSONArray();
            points.set(point);
            JSONObject body = new JSONObject();
            body.set("points", points);
            restTemplate.exchange(url("/collections/" + collection + "/points?wait=true"), HttpMethod.PUT,
                    jsonEntity(body.toString()), String.class);
        } catch (Exception e) {
            markDown(e);
        }
    }

    /**
     * 向量检索。
     *
     * @param filterKey    payload 字段名（为 null 则不过滤）
     * @param filterValue  payload 精确匹配值
     */
    public List<Scored> search(String collection, float[] vector, int limit, String filterKey, Object filterValue) {
        if (isQdrantUsable()) {
            try {
                JSONObject body = new JSONObject();
                body.set("query", vector);
                body.set("limit", limit);
                body.set("with_payload", true);
                if (filterKey != null && filterValue != null) {
                    JSONObject match = new JSONObject();
                    match.set("value", filterValue);
                    JSONObject cond = new JSONObject();
                    cond.set("key", filterKey);
                    cond.set("match", match);
                    JSONArray must = new JSONArray();
                    must.set(cond);
                    JSONObject filter = new JSONObject();
                    filter.set("must", must);
                    body.set("filter", filter);
                }
                ResponseEntity<String> resp = restTemplate.exchange(
                        url("/collections/" + collection + "/points/query"), HttpMethod.POST,
                        jsonEntity(body.toString()), String.class);
                List<Scored> out = parseSearch(resp.getBody());
                if (out != null) return out;
            } catch (Exception e) {
                markDown(e);
            }
        }
        return searchMemory(collection, vector, limit, filterKey, filterValue);
    }

    private List<Scored> parseSearch(String body) {
        if (body == null) return null;
        JSONObject json = JSONUtil.parseObj(body);
        JSONObject result = json.getJSONObject("result");
        if (result == null) return null;
        JSONArray points = result.getJSONArray("points"); // /points/query
        if (points == null) {
            points = json.getJSONArray("result");        // /points/search（旧格式）
        }
        if (points == null) return Collections.emptyList();
        List<Scored> out = new ArrayList<Scored>();
        for (int i = 0; i < points.size(); i++) {
            JSONObject p = points.getJSONObject(i);
            if (p == null) continue;
            JSONObject payload = p.getJSONObject("payload");
            out.add(new Scored(p.getLong("id", 0L), p.getDouble("score", 0d),
                    payload == null ? new JSONObject() : payload));
        }
        return out;
    }

    private List<Scored> searchMemory(String collection, float[] vector, int limit,
                                      String filterKey, Object filterValue) {
        Map<Long, MemPoint> m = memory.get(collection);
        if (m == null || m.isEmpty()) return Collections.emptyList();
        List<Scored> all = new ArrayList<Scored>();
        for (MemPoint p : m.values()) {
            if (filterKey != null && filterValue != null) {
                Object v = p.payload == null ? null : p.payload.get(filterKey);
                if (v == null || !String.valueOf(v).equals(String.valueOf(filterValue))) continue;
            }
            all.add(new Scored(p.id, EmbeddingService.cosine(vector, p.vector), p.payload));
        }
        Collections.sort(all, new Comparator<Scored>() {
            @Override
            public int compare(Scored a, Scored b) {
                return Double.compare(b.score, a.score);
            }
        });
        if (all.size() > limit) {
            return new ArrayList<Scored>(all.subList(0, limit));
        }
        return all;
    }

    public int memoryCount(String collection) {
        Map<Long, MemPoint> m = memory.get(collection);
        return m == null ? 0 : m.size();
    }

    public Map<String, Object> info() {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        info.put("enabled", enabled);
        info.put("qdrantUrl", baseUrl);
        info.put("backend", isQdrantUsable() ? "qdrant" : (enabled ? "memory-fallback" : "memory"));
        info.put("lastError", lastError);
        return info;
    }

    private HttpEntity<String> jsonEntity(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<String>(body, headers);
    }
}
