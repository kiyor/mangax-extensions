import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "E-Hentai Cosplay"
    versionCode = 7
    contentWarning = ContentWarning.NSFW

    source {
        lang = "all"
        baseUrl = "https://e-hentai.org"
    }
}
