package com.zenith.research;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UrlRedactionTest {

    @Test
    void keepsSchemeHostPortAndPathOnly() {
        assertThat(UrlRedaction.redact("https://user:pw@feeds.example.com:8443/a/b.xml?apikey=SECRET#frag")).isEqualTo("https://feeds.example.com:8443/a/b.xml");
        assertThat(UrlRedaction.redact("http://host/p")).isEqualTo("http://host/p");
    }

    @Test
    void userinfoWithoutPathAndAtSignInQueryOrPath() {
        assertThat(UrlRedaction.redact("http://u:p@host")).isEqualTo("http://host");
        assertThat(UrlRedaction.redact("http://host?mail=a@b.c")).isEqualTo("http://host");
        assertThat(UrlRedaction.redact("http://host/p@q?x=1")).isEqualTo("http://host/p@q");
        assertThat(UrlRedaction.redact("http://u@host/p#a?b")).isEqualTo("http://host/p");
    }

    @Test
    void ipv6Literal() {
        assertThat(UrlRedaction.redact("http://u:p@[2001:db8::1]:8080/f?k=SECRET")).isEqualTo("http://[2001:db8::1]:8080/f");
    }

    @Test
    void malformedAndNull() {
        assertThat(UrlRedaction.redact(null)).isEqualTo("null");
        assertThat(UrlRedaction.redact("")).isEmpty();
        assertThat(UrlRedaction.redact("not a url?token=SECRET")).isEqualTo("not a url");
        assertThat(UrlRedaction.redact("http://[::1/x?k=SECRET#f")).isEqualTo("http://[::1/x");
        assertThat(UrlRedaction.redact("://@@?#")).doesNotContain("?", "#");
    }

    @Test
    void redactInRewritesEveryUrlInText() {
        assertThat(UrlRedaction.redactIn("404 on GET request for \"https://a:b@x.io/p?key=SECRET\" and http://y.io/q#f done"))
            .isEqualTo("404 on GET request for \"https://x.io/p\" and http://y.io/q done");
        assertThat(UrlRedaction.redactIn(null)).isNull();
        assertThat(UrlRedaction.redactIn("no urls here")).isEqualTo("no urls here");
        assertThat(UrlRedaction.redactIn("failed http://z.io/p?token=S\nnext line\tkept")).isEqualTo("failed http://z.io/p\nnext line\tkept");
    }
}
