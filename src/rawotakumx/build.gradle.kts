import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Raw Otaku 中文"
    versionCode = 7
    contentWarning = ContentWarning.MIXED
    theme = "mangareader"

    source {
        lang = "zh"
        baseUrl = "https://rawotaku.com"
    }
}
