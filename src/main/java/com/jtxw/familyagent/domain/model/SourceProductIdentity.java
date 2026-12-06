package com.jtxw.familyagent.domain.model;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * @Author: jtxw
 * @Date: 2026/12/05 10:34:04
 * @Description: 根据来源商品和规格生成标识，独立于家庭商品的归一化名称
 */
public final class SourceProductIdentity {
    private static final Set<String> TAOBAO_HOSTS = Set.of("item.taobao.com", "detail.tmall.com", "detail.tmall.hk");
    private static final Set<String> UNSPECIFIED = Set.of("", "-", "无", "暂无", "默认", "默认款", "默认规格", "无规格");

    private SourceProductIdentity() { }

    public static String taobao(String explicitItemId, String link, String explicitSkuId, String specification) {
        String fromLink = itemId(link);
        if (explicitItemId != null && (!validId(explicitItemId) || fromLink != null && !fromLink.equals(explicitItemId))) {
            return null;
        }
        String item = explicitItemId == null ? fromLink : explicitItemId;
        if (item == null || explicitSkuId != null && !validId(explicitSkuId)) return null;

        String sku = Objects.toString(specification, "").strip();
        if (explicitSkuId != null) return item + ":sku:" + explicitSkuId;
        return UNSPECIFIED.contains(sku) ? item : item + ":spec:" + digest(sku);
    }

    public static String listing(String key) {
        if (key == null) return null;
        int variant = key.indexOf(':');
        return variant < 0 ? key : key.substring(0, variant);
    }

    public static boolean hasVariant(String key) {
        return key != null && key.contains(":");
    }

    public static boolean isTaobaoLink(String link) {
        return taobaoUri(link) != null;
    }

    private static String itemId(String link) {
        URI uri = taobaoUri(link);
        if (uri == null) return null;
        String item = null;
        for (String parameter : Objects.toString(uri.getRawQuery(), "").split("&")) {
            if (!parameter.startsWith("id=")) continue;
            String candidate = parameter.substring(3);
            if (item != null || !validId(candidate)) return null;
            item = candidate;
        }
        return item;
    }

    private static URI taobaoUri(String link) {
        if (link == null || link.isBlank()) return null;
        try {
            URI uri = URI.create(link.strip());
            String host = Objects.toString(uri.getHost(), "").toLowerCase(Locale.ROOT);
            String scheme = Objects.toString(uri.getScheme(), "").toLowerCase(Locale.ROOT);
            return TAOBAO_HOSTS.contains(host) && (scheme.equals("https") || scheme.equals("http"))
                    && uri.getUserInfo() == null ? uri : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static boolean validId(String value) {
        return value != null && value.matches("[0-9]{1,32}") && !value.matches("0+");
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
