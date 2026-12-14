import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "JJGirls"
    versionCode = 1
    contentWarning = ContentWarning.NSFW

    source {
        lang = "ja"
        baseUrl = "https://jjgirls.com"
    }
}
