package com.example.orders.ai.rag;

import com.example.orders.money.Money;
import org.springframework.core.env.Environment;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Period;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the policy documents (src/main/resources/ai/policies/*.md) the assistant answers from.
 *
 * Each file starts with front matter naming its title and who may read it:
 * <pre>
 * ---
 * title: Returns and refunds
 * audience: customer
 * ---
 * </pre>
 * Numbers that the application's settings decide are written as placeholders and filled in here, so the
 * assistant can never quote a rule the code no longer follows:
 * <ul>
 *   <li>{{orders.returns.window-days}} - the value as it is</li>
 *   <li>{{inr:orders.checkout.cod-max-order-value}} - an amount in rupees, "₹50,000"</li>
 *   <li>{{days:orders.cart.coupon-once-every}} - a period (P30D) in days, "30"</li>
 *   <li>{{hours:orders.cart.coupon-valid-for}} - a duration (PT48H) in hours, "48"</li>
 * </ul>
 * A placeholder naming a setting that does not exist fails the start instead of reaching a customer.
 */
@Component
public class PolicyDocumentLoader {

    static final String LOCATION = "classpath:ai/policies/*.md";

    /** Who may read a document: customers, delivery partners ("driver") or admins */
    public static final Set<String> AUDIENCES = Set.of("customer", "driver", "admin");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*(?:(inr|days|hours):)?([a-zA-Z0-9.\\-]+)\\s*}}");

    /**
     * One policy document after its placeholders were filled in.
     *
     * @param hash SHA-256 of the title, audience and filled-in text: it changes when the file or a setting it quotes changes
     */
    public record PolicyFile(String file, String title, String audience, String markdown, String hash) {}

    private final ResourcePatternResolver resources;
    private final Environment environment;

    public PolicyDocumentLoader(ResourcePatternResolver resources, Environment environment) {
        this.resources = resources;
        this.environment = environment;
    }

    /** Every policy document, sorted by file name. */
    public List<PolicyFile> load() {
        try {
            return Arrays.stream(resources.getResources(LOCATION))
                    .sorted(Comparator.comparing(r -> Objects.requireNonNull(r.getFilename())))
                    .map(this::read)
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list the policy documents in " + LOCATION, e);
        }
    }

    private PolicyFile read(Resource resource) {
        try {
            return parse(resource.getFilename(), resource.getContentAsString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read policy document " + resource.getFilename(), e);
        }
    }

    PolicyFile parse(String file, String raw) {
        String text = raw.replace("\r\n", "\n");
        if (!text.startsWith("---\n")) {
            throw new IllegalStateException(file + " must start with front matter (---) naming its title and audience");
        }
        int end = text.indexOf("\n---\n", 4);
        if (end < 0) {
            throw new IllegalStateException(file + ": the front matter has no closing ---");
        }
        Map<String, String> header = new LinkedHashMap<>();
        for (String line : text.substring(4, end).split("\n")) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                header.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
            }
        }
        String title = header.get("title");
        String audience = header.get("audience");
        if (title == null || title.isBlank()) {
            throw new IllegalStateException(file + ": the front matter needs a title");
        }
        if (!AUDIENCES.contains(audience)) {
            throw new IllegalStateException(file + ": audience must be one of " + AUDIENCES + ", not " + audience);
        }
        String markdown = fillIn(file, text.substring(end + 5)).strip();
        return new PolicyFile(file, title, audience, markdown, sha256(title + "\n" + audience + "\n" + markdown));
    }

    private String fillIn(String file, String text) {
        Matcher placeholder = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (placeholder.find()) {
            String setting = placeholder.group(2);
            String value = environment.getProperty(setting);
            if (value == null) {
                throw new IllegalStateException(file + " quotes the setting " + setting + ", which does not exist");
            }
            placeholder.appendReplacement(out, Matcher.quoteReplacement(format(placeholder.group(1), value)));
        }
        placeholder.appendTail(out);
        if (out.indexOf("{{") >= 0) {
            throw new IllegalStateException(file + " has a placeholder that is not written like {{setting}} or {{inr:setting}}");
        }
        return out.toString();
    }

    static String format(String kind, String value) {
        if (kind == null) {
            return value;
        }
        return switch (kind) {
            case "inr" -> Money.format(new BigDecimal(value), "INR").replaceAll("\\.00$", "");
            case "days" -> value.contains("T") ? String.valueOf(Duration.parse(value).toDays()) : String.valueOf(Period.parse(value).getDays());
            case "hours" -> String.valueOf(Duration.parse(value).toHours());
            default -> throw new IllegalArgumentException("Unknown placeholder format " + kind);
        };
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
