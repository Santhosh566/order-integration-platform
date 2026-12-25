package com.example.orders.ai.rag;

import com.example.orders.ai.rag.PolicyDocumentLoader.PolicyFile;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The policy documents read with the real application.yml, as the application reads them. */
class PolicyDocumentLoaderTest {

    @Test
    void everyDocument_hasATitleAnAudienceAndNoPlaceholderLeft() throws IOException {
        List<PolicyFile> files = loader(Map.of()).load();

        assertThat(files).extracting(PolicyFile::file).containsExactly(
                "admin-operations.md", "cancellations-changes.md", "coupons-wallet-giftcards.md", "delivery-slots.md",
                "driver-handbook.md", "invoices-gst.md", "payments-cod.md", "returns.md");
        assertThat(files).allSatisfy(file -> {
            assertThat(file.title()).isNotBlank();
            assertThat(PolicyDocumentLoader.AUDIENCES).contains(file.audience());
            assertThat(file.markdown()).doesNotContain("{{").doesNotStartWith("---");
        });
    }

    @Test
    void settingsAreQuotedFromTheConfiguration() throws IOException {
        Map<String, PolicyFile> files = byFile(loader(Map.of()).load());

        assertThat(files.get("returns.md").markdown()).contains("The return window is 7 days");
        assertThat(files.get("payments-cod.md").markdown())
                .contains("up to ₹50,000.")
                .contains("If 2 or more of your cash-on-delivery parcels");
        assertThat(files.get("coupons-wallet-giftcards.md").markdown())
                .contains("5% off, at most ₹500, valid for 48 hours")
                .contains("at most once every 30 days");
        assertThat(files.get("delivery-slots.md").markdown()).contains("choose from 6 delivery days");
        assertThat(files.get("driver-handbook.md").markdown()).contains("You earn ₹40 for each delivery").contains("after 7 days");
    }

    @Test
    void theHashChangesOnlyForTheFileWhoseSettingChanged() throws IOException {
        Map<String, PolicyFile> before = byFile(loader(Map.of()).load());
        Map<String, PolicyFile> again = byFile(loader(Map.of()).load());
        Map<String, PolicyFile> after = byFile(loader(Map.of("orders.returns.window-days", "10")).load());

        assertThat(again.get("returns.md").hash()).isEqualTo(before.get("returns.md").hash());
        assertThat(after.get("returns.md").hash()).isNotEqualTo(before.get("returns.md").hash());
        assertThat(after.get("returns.md").markdown()).contains("The return window is 10 days");
        assertThat(after.get("payments-cod.md").hash()).isEqualTo(before.get("payments-cod.md").hash());
    }

    @Test
    void aBrokenDocumentFailsLoudly() throws IOException {
        PolicyDocumentLoader loader = loader(Map.of());

        assertThatThrownBy(() -> loader.parse("x.md", "# No front matter"))
                .hasMessageContaining("must start with front matter");
        assertThatThrownBy(() -> loader.parse("x.md", "---\ntitle: X\naudience: everyone\n---\ntext"))
                .hasMessageContaining("audience must be one of");
        assertThatThrownBy(() -> loader.parse("x.md", "---\ntitle: X\naudience: customer\n---\n{{orders.no-such-setting}}"))
                .hasMessageContaining("orders.no-such-setting, which does not exist");
    }

    @Test
    void formats() {
        assertThat(PolicyDocumentLoader.format("inr", "123456")).isEqualTo("₹1,23,456");
        assertThat(PolicyDocumentLoader.format("inr", "99.50")).isEqualTo("₹99.50");
        assertThat(PolicyDocumentLoader.format("days", "P30D")).isEqualTo("30");
        assertThat(PolicyDocumentLoader.format("days", "PT72H")).isEqualTo("3");
        assertThat(PolicyDocumentLoader.format("hours", "PT48H")).isEqualTo("48");
        assertThat(PolicyDocumentLoader.format(null, "7")).isEqualTo("7");
    }

    /** application.yml as the application reads it, with some settings changed. */
    private static PolicyDocumentLoader loader(Map<String, Object> overrides) throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                .forEach(source -> environment.getPropertySources().addLast(source));
        environment.getPropertySources().addFirst(new MapPropertySource("test", overrides));
        return new PolicyDocumentLoader(new PathMatchingResourcePatternResolver(), environment);
    }

    private static Map<String, PolicyFile> byFile(List<PolicyFile> files) {
        return files.stream().collect(Collectors.toMap(PolicyFile::file, Function.identity()));
    }
}
