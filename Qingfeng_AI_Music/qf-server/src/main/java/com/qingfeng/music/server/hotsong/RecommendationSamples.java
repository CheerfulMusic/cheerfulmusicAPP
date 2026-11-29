package com.qingfeng.music.server.hotsong;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Curated songs supplied by the site owner. Object names include a content hash. */
public final class RecommendationSamples {
    private RecommendationSamples() {}
    public record Song(String id, String title, String genre, String audio) {}
    public static final List<Song> SONGS = List.of(
        new Song("feng-ye-xing", "风夜行", "华语流行", "/media/sample-feng-ye-xing-v1-preview-128.mp3"),
        new Song("ming-chui-si-hai", "灵玥 名垂四海", "华语流行", "/media/sample-ming-chui-si-hai-v1-preview-128.mp3"),
        new Song("liu-lang-shi-ren", "流浪诗人", "华语流行", "/media/sample-liu-lang-shi-ren-v1-preview-128.mp3"),
        new Song("luo-yu-de-cao-chang", "落雨的操场", "华语流行", "/media/sample-luo-yu-de-cao-chang-v1-preview-128.mp3"),
        new Song("mei-jian-fu-yun", "眉间浮云", "华语流行", "/media/sample-mei-jian-fu-yun-v1-preview-128.mp3"),
        new Song("wu-ren-dai-ti", "无人代替", "华语流行", "/media/sample-wu-ren-dai-ti-v1-preview-128.mp3"),
        new Song("wu-ren-qu", "无人区", "华语流行", "/media/sample-wu-ren-qu-v1-preview-128.mp3"),
        new Song("wu-ye-zhi-shi", "午夜之时", "华语流行", "/media/sample-wu-ye-zhi-shi-v1-preview-128.mp3"),
        new Song("meng-de-chi-bang", "梦的翅膀受了伤", "电子", "/media/sample-meng-de-chi-bang-v1-preview-128.mp3"),
        new Song("after-midnight", "AFTER MIDNIGHT", "欧美流行", "/media/sample-after-midnight-v1-preview-128.mp3"),
        new Song("if-you-wanna-feel-me", "if you wanna feel me", "欧美流行", "/media/sample-if-you-wanna-feel-me-v1-preview-128.mp3"),
        new Song("where-the-wind-goes", "Where the Wind Goes", "欧美流行", "/media/sample-where-the-wind-goes-v1-preview-128.mp3"),
        new Song("body-language", "Body Language", "House", "/media/recommendations/body-language-8e59749c37e9-preview-128.mp3"),
        new Song("into-the-sun", "Into the Sun", "House", "/media/recommendations/into-the-sun-70d136c3fe1d-preview-128.mp3"),
        new Song("one-more-night", "One More Night", "House", "/media/recommendations/one-more-night-3e375188eafa-preview-128.mp3"),
        new Song("all-night-one-more-time", "All Night One More Time", "电子", "/media/recommendations/all-night-one-more-time-2f881a6c54ab-preview-128.mp3"),
        new Song("euphoric-drop", "Euphoric Drop", "电子", "/media/recommendations/euphoric-drop-bceceadc198d-preview-128.mp3"),
        new Song("i-run-this-show", "I Run This Show", "电子", "/media/recommendations/i-run-this-show-3c234aa9e239-preview-128.mp3"),
        new Song("light-it-up", "LIGHT IT UP", "电子", "/media/recommendations/light-it-up-14f42b2a754b-preview-128.mp3"),
        new Song("cant-stop-this-feeling", "Can't Stop This Feeling", "欧美流行", "/media/recommendations/cant-stop-this-feeling-34244d3c6efc-preview-128.mp3"),
        new Song("midnight-call", "Midnight Call", "欧美流行", "/media/recommendations/midnight-call-8a6cdb33c69e-preview-128.mp3"),
        new Song("summer-on-repeat", "Summer on Repeat", "欧美流行", "/media/recommendations/summer-on-repeat-68e4b531c543-preview-128.mp3"),
        new Song("golden-hour-love", "GOLDEN HOUR LOVE", "R&B", "/media/recommendations/golden-hour-love-b4e20d8073b2-preview-128.mp3"),
        new Song("no-reply", "NO REPLY", "R&B", "/media/recommendations/no-reply-42144aef3320-preview-128.mp3"),
        new Song("too-close", "TOO CLOSE", "R&B", "/media/recommendations/too-close-6e798ee02c65-preview-128.mp3"),
        new Song("big-motion", "BIG MOTION", "Hip-Hop", "/media/recommendations/big-motion-d6449a11e9c6-preview-128.mp3"),
        new Song("running-through-my-mind", "RUNNING THROUGH MY MIND", "Hip-Hop", "/media/recommendations/running-through-my-mind-226bea4d3e2d-preview-128.mp3"),
        new Song("westside-summer", "WESTSIDE SUMMER", "Hip-Hop", "/media/recommendations/westside-summer-d24a68d80b9e-preview-128.mp3"));

    private static final List<Song> DISCOVER_ROCK = List.of(
        new Song("bicycle-weather", "Bicycle Weather", "摇滚", "/media/recommendations/bicycle-weather-efad57f38eeb-preview-128.mp3"),
        new Song("southbank-under-rain", "Southbank Under Rain", "摇滚", "/media/recommendations/southbank-under-rain-d3e9a13d8ce0-preview-128.mp3"),
        new Song("town-hall-steps", "Town Hall Steps", "摇滚", "/media/recommendations/town-hall-steps-0cbb13d6a29b-preview-128.mp3"),
        new Song("cardboard-corners", "Cardboard Corners", "摇滚", "/media/recommendations/cardboard-corners-468267313021-preview-128.mp3"),
        new Song("nothing-left-to-lose", "NOTHING LEFT TO LOSE", "摇滚", "/media/recommendations/nothing-left-to-lose-d4bfb6848fe8-preview-128.mp3"),
        new Song("your-side-of-the-tape", "Your Side of the Tape", "摇滚", "/media/recommendations/your-side-of-the-tape-746cee268a24-preview-128.mp3"));

    public static Optional<Song> playbackSong(String id) {
        return playbackSongs().filter(song -> song.id().equals(id)).findFirst();
    }

    public static java.util.stream.Stream<Song> playbackSongs() {
        return java.util.stream.Stream.concat(SONGS.stream(), DISCOVER_ROCK.stream());
    }

    private static final Map<String, String> OBJECTS = Map.ofEntries(
        Map.entry("recommendations/nyc-summit-iron-and-steam-cfa3642f9867-original.mp3", "qingfeng/recommendation-samples/20261128/original/cfa3642f9867/nyc-summit-iron-and-steam-cfa3642f9867-original.mp3"),
        Map.entry("recommendations/nyc-summit-iron-and-steam-6e69c519f13c-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/6e69c519f13c/nyc-summit-iron-and-steam-6e69c519f13c-cover.jpg"),
        Map.entry("recommendations/nyc-summit-avenue-at-4-am-artwork-07a702c75de4-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/07a702c75de4/nyc-summit-avenue-at-4-am-artwork-07a702c75de4-cover.jpg"),
        Map.entry("recommendations/nyc-summit-crosstown-at-three-artwork-2fcbcba5717b-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/2fcbcba5717b/nyc-summit-crosstown-at-three-artwork-2fcbcba5717b-cover.jpg"),
        Map.entry("recommendations/nyc-summit-you-and-me-artwork-696b37216279-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/696b37216279/nyc-summit-you-and-me-artwork-696b37216279-cover.jpg"),
        Map.entry("recommendations/nyc-summit-new-york-feel-right-artwork-bf8a45a44332-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/bf8a45a44332/nyc-summit-new-york-feel-right-artwork-bf8a45a44332-cover.jpg"),
        Map.entry("recommendations/nyc-summit-welcome-to-new-york-artwork-ac9525df6bc0-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/ac9525df6bc0/nyc-summit-welcome-to-new-york-artwork-ac9525df6bc0-cover.jpg"),
        Map.entry("recommendations/nyc-summit-i-crossed-new-york-artwork-aaecf17a2f9d-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/aaecf17a2f9d/nyc-summit-i-crossed-new-york-artwork-aaecf17a2f9d-cover.jpg"),
        Map.entry("recommendations/nyc-summit-i-come-to-new-york-artwork-147eba53e95b-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/147eba53e95b/nyc-summit-i-come-to-new-york-artwork-147eba53e95b-cover.jpg"),
        Map.entry("recommendations/nyc-summit-calling-my-name-artwork-94ac8f3d4bf2-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/94ac8f3d4bf2/nyc-summit-calling-my-name-artwork-94ac8f3d4bf2-cover.jpg"),
        Map.entry("recommendations/nyc-summit-corner-of-new-york-artwork-19eae3899b24-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/19eae3899b24/nyc-summit-corner-of-new-york-artwork-19eae3899b24-cover.jpg"),
        Map.entry("recommendations/nyc-summit-new-york-slow-tide-artwork-3fe076dfbe6d-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/3fe076dfbe6d/nyc-summit-new-york-slow-tide-artwork-3fe076dfbe6d-cover.jpg"),
        Map.entry("recommendations/nyc-summit-crosstown-at-three-2e84182e9e81-original.mp3", "qingfeng/recommendation-samples/20261128/original/2e84182e9e81/nyc-summit-crosstown-at-three-2e84182e9e81-original.mp3"),
        Map.entry("recommendations/nyc-summit-crosstown-at-three-07665451e6d0-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/07665451e6d0/nyc-summit-crosstown-at-three-07665451e6d0-cover.jpg"),
        Map.entry("recommendations/nyc-summit-avenue-at-4-am-e7d2c4adf8bc-original.mp3", "qingfeng/recommendation-samples/20261128/original/e7d2c4adf8bc/nyc-summit-avenue-at-4-am-e7d2c4adf8bc-original.mp3"),
        Map.entry("recommendations/nyc-summit-avenue-at-4-am-770d7ebb4e35-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/770d7ebb4e35/nyc-summit-avenue-at-4-am-770d7ebb4e35-cover.jpg"),
        Map.entry("recommendations/nyc-summit-new-york-feel-right-44f4aca56e11-original.mp3", "qingfeng/recommendation-samples/20261128/original/44f4aca56e11/nyc-summit-new-york-feel-right-44f4aca56e11-original.mp3"),
        Map.entry("recommendations/nyc-summit-new-york-feel-right-4df0fd7041ce-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/4df0fd7041ce/nyc-summit-new-york-feel-right-4df0fd7041ce-cover.jpg"),
        Map.entry("recommendations/nyc-summit-you-and-me-455496d7a37a-original.mp3", "qingfeng/recommendation-samples/20261128/original/455496d7a37a/nyc-summit-you-and-me-455496d7a37a-original.mp3"),
        Map.entry("recommendations/nyc-summit-you-and-me-aafce0998b2d-cover.jpg", "qingfeng/recommendation-samples/20261128/cover/aafce0998b2d/nyc-summit-you-and-me-aafce0998b2d-cover.jpg"),
        Map.entry("recommendations/nyc-summit-welcome-to-new-york-5e20350ed60f-original.mp3", "qingfeng/recommendation-samples/20261127/original/5e20350ed60f/nyc-summit-welcome-to-new-york-5e20350ed60f-original.mp3"),
        Map.entry("recommendations/nyc-summit-welcome-to-new-york-01815718f853-cover.jpg", "qingfeng/recommendation-samples/20261127/cover/01815718f853/nyc-summit-welcome-to-new-york-01815718f853-cover.jpg"),
        Map.entry("recommendations/nyc-summit-i-crossed-new-york-b9474b5f8aba-original.mp3", "qingfeng/recommendation-samples/20261127/original/b9474b5f8aba/nyc-summit-i-crossed-new-york-b9474b5f8aba-original.mp3"),
        Map.entry("recommendations/nyc-summit-i-crossed-new-york-f03d39630a54-cover.jpg", "qingfeng/recommendation-samples/20261127/cover/f03d39630a54/nyc-summit-i-crossed-new-york-f03d39630a54-cover.jpg"),
        Map.entry("recommendations/nyc-summit-i-come-to-new-york-afa118f0f352-original.mp3", "qingfeng/recommendation-samples/20261127/original/afa118f0f352/nyc-summit-i-come-to-new-york-afa118f0f352-original.mp3"),
        Map.entry("recommendations/nyc-summit-i-come-to-new-york-fc766f5d31af-cover.jpg", "qingfeng/recommendation-samples/20261127/cover/fc766f5d31af/nyc-summit-i-come-to-new-york-fc766f5d31af-cover.jpg"),
        Map.entry("recommendations/nyc-summit-calling-my-name-d888eade954b-original.mp3", "qingfeng/recommendation-samples/20261127/original/d888eade954b/nyc-summit-calling-my-name-d888eade954b-original.mp3"),
        Map.entry("recommendations/nyc-summit-calling-my-name-bbbdfc7c86ba-cover.jpg", "qingfeng/recommendation-samples/20261127/cover/bbbdfc7c86ba/nyc-summit-calling-my-name-bbbdfc7c86ba-cover.jpg"),
        Map.entry("recommendations/nyc-summit-corner-of-new-york-11af77fbce2c-original.mp3", "qingfeng/recommendation-samples/20261127/original/11af77fbce2c/nyc-summit-corner-of-new-york-11af77fbce2c-original.mp3"),
        Map.entry("recommendations/nyc-summit-corner-of-new-york-b192c8ccf285-cover.jpg", "qingfeng/recommendation-samples/20261127/cover/b192c8ccf285/nyc-summit-corner-of-new-york-b192c8ccf285-cover.jpg"),
        Map.entry("recommendations/nyc-summit-new-york-slow-tide-9b7fedfb2c7f-original.mp3", "qingfeng/recommendation-samples/20261127/original/9b7fedfb2c7f/nyc-summit-new-york-slow-tide-9b7fedfb2c7f-original.mp3"),
        Map.entry("recommendations/nyc-summit-new-york-slow-tide-077b5ef7614a-cover.jpg", "qingfeng/recommendation-samples/20261127/cover/077b5ef7614a/nyc-summit-new-york-slow-tide-077b5ef7614a-cover.jpg"),
        Map.entry("recommendations/bicycle-weather-efad57f38eeb-preview-128.mp3", "qingfeng/recommendation-samples/20261125/audio/efad57f38eeb/bicycle-weather-efad57f38eeb-preview-128.mp3"),
        Map.entry("recommendations/bicycle-weather-3c00cac6dfa5-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/3c00cac6dfa5/bicycle-weather-3c00cac6dfa5-cover.jpg"),
        Map.entry("recommendations/southbank-under-rain-d3e9a13d8ce0-preview-128.mp3", "qingfeng/recommendation-samples/20261125/audio/d3e9a13d8ce0/southbank-under-rain-d3e9a13d8ce0-preview-128.mp3"),
        Map.entry("recommendations/southbank-under-rain-6dfe4a29f8c1-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/6dfe4a29f8c1/southbank-under-rain-6dfe4a29f8c1-cover.jpg"),
        Map.entry("recommendations/town-hall-steps-0cbb13d6a29b-preview-128.mp3", "qingfeng/recommendation-samples/20261125/audio/0cbb13d6a29b/town-hall-steps-0cbb13d6a29b-preview-128.mp3"),
        Map.entry("recommendations/town-hall-steps-f239be1445e2-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/f239be1445e2/town-hall-steps-f239be1445e2-cover.jpg"),
        Map.entry("recommendations/jixiangwu-hero-361167958fda-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/361167958fda/jixiangwu-hero-361167958fda-cover.jpg"),
        Map.entry("recommendations/prayer-beneath-the-stars-hero-7761229f5dee-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/7761229f5dee/prayer-beneath-the-stars-hero-7761229f5dee-cover.jpg"),
        Map.entry("recommendations/zui-hua-jazz-40bfdd86480a-preview-128.mp3", "qingfeng/recommendation-samples/20261125/audio/40bfdd86480a/zui-hua-jazz-40bfdd86480a-preview-128.mp3"),
        Map.entry("recommendations/zui-hua-jazz-104265deb8d9-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/104265deb8d9/zui-hua-jazz-104265deb8d9-cover.jpg"),
        Map.entry("recommendations/nothing-left-to-lose-d4bfb6848fe8-preview-128.mp3", "qingfeng/recommendation-samples/20261125/audio/d4bfb6848fe8/nothing-left-to-lose-d4bfb6848fe8-preview-128.mp3"),
        Map.entry("recommendations/nothing-left-to-lose-9421622df894-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/9421622df894/nothing-left-to-lose-9421622df894-cover.jpg"),
        Map.entry("recommendations/your-side-of-the-tape-746cee268a24-preview-128.mp3", "qingfeng/recommendation-samples/20261125/audio/746cee268a24/your-side-of-the-tape-746cee268a24-preview-128.mp3"),
        Map.entry("recommendations/your-side-of-the-tape-3c8c5d8da93c-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/3c8c5d8da93c/your-side-of-the-tape-3c8c5d8da93c-cover.jpg"),
        Map.entry("recommendations/christmas-feels-like-home-757a61943433-preview-128.mp3", "qingfeng/recommendation-samples/20261125/audio/757a61943433/christmas-feels-like-home-757a61943433-preview-128.mp3"),
        Map.entry("recommendations/prayer-beneath-the-stars-419248e9a652-preview-128.mp3", "qingfeng/recommendation-samples/20261125/audio/419248e9a652/prayer-beneath-the-stars-419248e9a652-preview-128.mp3"),
        Map.entry("recommendations/cardboard-corners-468267313021-preview-128.mp3", "qingfeng/recommendation-samples/20261125/audio/468267313021/cardboard-corners-468267313021-preview-128.mp3"),
        Map.entry("recommendations/christmas-feels-like-home-8c41c0110196-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/8c41c0110196/christmas-feels-like-home-8c41c0110196-cover.jpg"),
        Map.entry("recommendations/prayer-beneath-the-stars-5ed3738cf46d-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/5ed3738cf46d/prayer-beneath-the-stars-5ed3738cf46d-cover.jpg"),
        Map.entry("recommendations/cardboard-corners-ef3e80c9a905-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/ef3e80c9a905/cardboard-corners-ef3e80c9a905-cover.jpg"),
        Map.entry("recommendations/snow-on-the-floor-7cc079e30cdf-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/7cc079e30cdf/snow-on-the-floor-7cc079e30cdf-cover.jpg"),
        Map.entry("recommendations/navidad-f76ea270de14-cover.jpg", "qingfeng/recommendation-samples/20261125/cover/f76ea270de14/navidad-f76ea270de14-cover.jpg"),
        Map.entry("recommendations/westside-summer-d24a68d80b9e-preview-128.mp3", "qingfeng/recommendation-samples/20261123/audio/d24a68d80b9e/westside-summer-d24a68d80b9e-preview-128.mp3"),
        Map.entry("recommendations/westside-summer-3b0b2556d9e1-cover.jpg", "qingfeng/recommendation-samples/20261123/cover/3b0b2556d9e1/westside-summer-3b0b2556d9e1-cover.jpg"),
        Map.entry("recommendations/golden-hour-love-b4e20d8073b2-preview-128.mp3", "qingfeng/recommendation-samples/20261123/audio/b4e20d8073b2/golden-hour-love-b4e20d8073b2-preview-128.mp3"),
        Map.entry("recommendations/golden-hour-love-2fb54a11171e-cover.jpg", "qingfeng/recommendation-samples/20261123/cover/2fb54a11171e/golden-hour-love-2fb54a11171e-cover.jpg"),
        Map.entry("recommendations/no-reply-42144aef3320-preview-128.mp3", "qingfeng/recommendation-samples/20261123/audio/42144aef3320/no-reply-42144aef3320-preview-128.mp3"),
        Map.entry("recommendations/no-reply-549f59a34c11-cover.jpg", "qingfeng/recommendation-samples/20261123/cover/549f59a34c11/no-reply-549f59a34c11-cover.jpg"),
        Map.entry("recommendations/too-close-6e798ee02c65-preview-128.mp3", "qingfeng/recommendation-samples/20261123/audio/6e798ee02c65/too-close-6e798ee02c65-preview-128.mp3"),
        Map.entry("recommendations/too-close-f8d10981dcc0-cover.jpg", "qingfeng/recommendation-samples/20261123/cover/f8d10981dcc0/too-close-f8d10981dcc0-cover.jpg"),
        Map.entry("recommendations/big-motion-d6449a11e9c6-preview-128.mp3", "qingfeng/recommendation-samples/20261123/audio/d6449a11e9c6/big-motion-d6449a11e9c6-preview-128.mp3"),
        Map.entry("recommendations/big-motion-42ddce81c4a2-cover.jpg", "qingfeng/recommendation-samples/20261123/cover/42ddce81c4a2/big-motion-42ddce81c4a2-cover.jpg"),
        Map.entry("recommendations/running-through-my-mind-226bea4d3e2d-preview-128.mp3", "qingfeng/recommendation-samples/20261123/audio/226bea4d3e2d/running-through-my-mind-226bea4d3e2d-preview-128.mp3"),
        Map.entry("recommendations/running-through-my-mind-929b4cf02f9a-cover.jpg", "qingfeng/recommendation-samples/20261123/cover/929b4cf02f9a/running-through-my-mind-929b4cf02f9a-cover.jpg"),
        Map.entry("recommendations/vocal-hu-ran-xia-qi-yu-b6f3f97e3182-preview-128.mp3", "qingfeng/recommendation-samples/20261120/audio/b6f3f97e3182/vocal-hu-ran-xia-qi-yu-b6f3f97e3182-preview-128.mp3"),
        Map.entry("recommendations/vocal-hu-ran-xia-qi-yu-8f41f4f0460a-cover.jpg", "qingfeng/recommendation-samples/20261120/cover/8f41f4f0460a/vocal-hu-ran-xia-qi-yu-8f41f4f0460a-cover.jpg"),
        Map.entry("recommendations/vocal-liu-lang-shi-ren-58376af9823c-preview-128.mp3", "qingfeng/recommendation-samples/20261120/audio/58376af9823c/vocal-liu-lang-shi-ren-58376af9823c-preview-128.mp3"),
        Map.entry("recommendations/vocal-liu-lang-shi-ren-e187026fea88-cover.jpg", "qingfeng/recommendation-samples/20261120/cover/e187026fea88/vocal-liu-lang-shi-ren-e187026fea88-cover.jpg"),
        Map.entry("recommendations/vocal-ming-tian-zai-shuo-5fb7dd7a316d-preview-128.mp3", "qingfeng/recommendation-samples/20261120/audio/5fb7dd7a316d/vocal-ming-tian-zai-shuo-5fb7dd7a316d-preview-128.mp3"),
        Map.entry("recommendations/vocal-ming-tian-zai-shuo-abb350e340c7-cover.jpg", "qingfeng/recommendation-samples/20261120/cover/abb350e340c7/vocal-ming-tian-zai-shuo-abb350e340c7-cover.jpg"),
        Map.entry("recommendations/vocal-zou-le-na-me-yuan-5ecdb2d00d7a-preview-128.mp3", "qingfeng/recommendation-samples/20261120/audio/5ecdb2d00d7a/vocal-zou-le-na-me-yuan-5ecdb2d00d7a-preview-128.mp3"),
        Map.entry("recommendations/vocal-zou-le-na-me-yuan-4e668639a1a1-cover.jpg", "qingfeng/recommendation-samples/20261120/cover/4e668639a1a1/vocal-zou-le-na-me-yuan-4e668639a1a1-cover.jpg"),
        Map.entry("explore-love-v1.webp", "qingfeng/recommendation-samples/20261119/cover/bfeb8fbf154f/explore-love-v1.webp"),
        Map.entry("explore-guofeng-v1.svg", "qingfeng/recommendation-samples/20261119/cover/a1f2b7d7bf16/explore-guofeng-v1.svg"),
        Map.entry("explore-family-v1.webp", "qingfeng/recommendation-samples/20261119/cover/85bd1657b6b3/explore-family-v1.webp"),
        Map.entry("explore-travel-v1.webp", "qingfeng/recommendation-samples/20261119/cover/0c4d6638746a/explore-travel-v1.webp"),
        Map.entry("explore-instrumental-v1.jpg", "qingfeng/recommendation-samples/20261119/cover/2c2b7a5895fd/explore-instrumental-v1.jpg"),
        Map.entry("explore-electronic-v1.jpg", "qingfeng/recommendation-samples/20261119/cover/964c9ed3be67/explore-electronic-v1.jpg"),
        Map.entry("explore-disco-v1.jpg", "qingfeng/recommendation-samples/20261119/cover/4338828721de/explore-disco-v1.jpg"),
        Map.entry("explore-rock-v1.jpg", "qingfeng/recommendation-samples/20261119/cover/00f6b6e417d8/explore-rock-v1.jpg"),
        Map.entry("sample-feng-ye-xing-v1.mp3", "qingfeng/recommendation-samples/20261118/original/686329f818bc/sample-feng-ye-xing-v1.mp3"),
        Map.entry("sample-feng-ye-xing-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/22c66d4eb1ca/sample-feng-ye-xing-v1-preview-128.mp3"),
        Map.entry("sample-feng-ye-xing-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/2c2b7a5895fd/sample-feng-ye-xing-v1-cover.jpg"),
        Map.entry("sample-ming-chui-si-hai-v1.mp3", "qingfeng/recommendation-samples/20261118/original/a232d55b2928/sample-ming-chui-si-hai-v1.mp3"),
        Map.entry("sample-ming-chui-si-hai-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/b93e1b37649a/sample-ming-chui-si-hai-v1-preview-128.mp3"),
        Map.entry("sample-ming-chui-si-hai-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/d13cad0bd45d/sample-ming-chui-si-hai-v1-cover.jpg"),
        Map.entry("sample-liu-lang-shi-ren-v1.mp3", "qingfeng/recommendation-samples/20261118/original/50e10320b7af/sample-liu-lang-shi-ren-v1.mp3"),
        Map.entry("sample-liu-lang-shi-ren-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/38982b6e494a/sample-liu-lang-shi-ren-v1-preview-128.mp3"),
        Map.entry("sample-liu-lang-shi-ren-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/00f6b6e417d8/sample-liu-lang-shi-ren-v1-cover.jpg"),
        Map.entry("sample-luo-yu-de-cao-chang-v1.mp3", "qingfeng/recommendation-samples/20261118/original/4f62652ce53d/sample-luo-yu-de-cao-chang-v1.mp3"),
        Map.entry("sample-luo-yu-de-cao-chang-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/0220c9dc57c5/sample-luo-yu-de-cao-chang-v1-preview-128.mp3"),
        Map.entry("sample-luo-yu-de-cao-chang-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/dd030f7cfbd2/sample-luo-yu-de-cao-chang-v1-cover.jpg"),
        Map.entry("sample-mei-jian-fu-yun-v1.mp3", "qingfeng/recommendation-samples/20261118/original/7532a1af5c88/sample-mei-jian-fu-yun-v1.mp3"),
        Map.entry("sample-mei-jian-fu-yun-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/8d073ed8655f/sample-mei-jian-fu-yun-v1-preview-128.mp3"),
        Map.entry("sample-mei-jian-fu-yun-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/7232cc6e8753/sample-mei-jian-fu-yun-v1-cover.jpg"),
        Map.entry("sample-wu-ren-dai-ti-v1.mp3", "qingfeng/recommendation-samples/20261118/original/9f0049f70a05/sample-wu-ren-dai-ti-v1.mp3"),
        Map.entry("sample-wu-ren-dai-ti-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/b935566a8e41/sample-wu-ren-dai-ti-v1-preview-128.mp3"),
        Map.entry("sample-wu-ren-dai-ti-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/39c83ab25ca7/sample-wu-ren-dai-ti-v1-cover.jpg"),
        Map.entry("sample-wu-ren-qu-v1.mp3", "qingfeng/recommendation-samples/20261118/original/91472125aa2d/sample-wu-ren-qu-v1.mp3"),
        Map.entry("sample-wu-ren-qu-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/44ba19c8f10c/sample-wu-ren-qu-v1-preview-128.mp3"),
        Map.entry("sample-wu-ren-qu-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/c8c72b5bc21f/sample-wu-ren-qu-v1-cover.jpg"),
        Map.entry("sample-wu-ye-zhi-shi-v1.mp3", "qingfeng/recommendation-samples/20261118/original/a43f1d007364/sample-wu-ye-zhi-shi-v1.mp3"),
        Map.entry("sample-wu-ye-zhi-shi-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/85caa0fbde16/sample-wu-ye-zhi-shi-v1-preview-128.mp3"),
        Map.entry("sample-wu-ye-zhi-shi-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/4338828721de/sample-wu-ye-zhi-shi-v1-cover.jpg"),
        Map.entry("sample-meng-de-chi-bang-v1.mp3", "qingfeng/recommendation-samples/20261118/original/9eb39b442789/sample-meng-de-chi-bang-v1.mp3"),
        Map.entry("sample-meng-de-chi-bang-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/604cf455628c/sample-meng-de-chi-bang-v1-preview-128.mp3"),
        Map.entry("sample-meng-de-chi-bang-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/d6970859a663/sample-meng-de-chi-bang-v1-cover.jpg"),
        Map.entry("sample-after-midnight-v1.mp3", "qingfeng/recommendation-samples/20261118/original/2420e68a6615/sample-after-midnight-v1.mp3"),
        Map.entry("sample-after-midnight-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/81f05f0bc210/sample-after-midnight-v1-preview-128.mp3"),
        Map.entry("sample-after-midnight-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/96c87fa9ce5d/sample-after-midnight-v1-cover.jpg"),
        Map.entry("sample-if-you-wanna-feel-me-v1.mp3", "qingfeng/recommendation-samples/20261118/original/55e9c6484abd/sample-if-you-wanna-feel-me-v1.mp3"),
        Map.entry("sample-if-you-wanna-feel-me-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/d7a36f814716/sample-if-you-wanna-feel-me-v1-preview-128.mp3"),
        Map.entry("sample-if-you-wanna-feel-me-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/912f661b3f41/sample-if-you-wanna-feel-me-v1-cover.jpg"),
        Map.entry("sample-where-the-wind-goes-v1.mp3", "qingfeng/recommendation-samples/20261118/original/a52c6ce07d83/sample-where-the-wind-goes-v1.mp3"),
        Map.entry("sample-where-the-wind-goes-v1-preview-128.mp3", "qingfeng/recommendation-samples/20261118/audio/0c02a67bf367/sample-where-the-wind-goes-v1-preview-128.mp3"),
        Map.entry("sample-where-the-wind-goes-v1-cover.jpg", "qingfeng/recommendation-samples/20261118/cover/df8ceefe125e/sample-where-the-wind-goes-v1-cover.jpg"),
        Map.entry("recommendations/body-language-75866f9525b8-original.mp3", "qingfeng/recommendation-samples/20261119/original/75866f9525b8/body-language-75866f9525b8-original.mp3"),
        Map.entry("recommendations/body-language-8e59749c37e9-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/8e59749c37e9/body-language-8e59749c37e9-preview-128.mp3"),
        Map.entry("recommendations/body-language-c251e80045fe-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/c251e80045fe/body-language-c251e80045fe-cover.jpg"),
        Map.entry("recommendations/into-the-sun-b23db1cfb49c-original.mp3", "qingfeng/recommendation-samples/20261119/original/b23db1cfb49c/into-the-sun-b23db1cfb49c-original.mp3"),
        Map.entry("recommendations/into-the-sun-70d136c3fe1d-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/70d136c3fe1d/into-the-sun-70d136c3fe1d-preview-128.mp3"),
        Map.entry("recommendations/into-the-sun-297c430b1904-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/297c430b1904/into-the-sun-297c430b1904-cover.jpg"),
        Map.entry("recommendations/one-more-night-2e2b17e5fe33-original.mp3", "qingfeng/recommendation-samples/20261119/original/2e2b17e5fe33/one-more-night-2e2b17e5fe33-original.mp3"),
        Map.entry("recommendations/one-more-night-3e375188eafa-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/3e375188eafa/one-more-night-3e375188eafa-preview-128.mp3"),
        Map.entry("recommendations/one-more-night-f04f4723634a-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/f04f4723634a/one-more-night-f04f4723634a-cover.jpg"),
        Map.entry("recommendations/all-night-one-more-time-08527ffd4e13-original.mp3", "qingfeng/recommendation-samples/20261119/original/08527ffd4e13/all-night-one-more-time-08527ffd4e13-original.mp3"),
        Map.entry("recommendations/all-night-one-more-time-2f881a6c54ab-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/2f881a6c54ab/all-night-one-more-time-2f881a6c54ab-preview-128.mp3"),
        Map.entry("recommendations/all-night-one-more-time-2a75588e032c-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/2a75588e032c/all-night-one-more-time-2a75588e032c-cover.jpg"),
        Map.entry("recommendations/euphoric-drop-7ccede996f95-original.mp3", "qingfeng/recommendation-samples/20261119/original/7ccede996f95/euphoric-drop-7ccede996f95-original.mp3"),
        Map.entry("recommendations/euphoric-drop-bceceadc198d-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/bceceadc198d/euphoric-drop-bceceadc198d-preview-128.mp3"),
        Map.entry("recommendations/euphoric-drop-ded7c496d5d0-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/ded7c496d5d0/euphoric-drop-ded7c496d5d0-cover.jpg"),
        Map.entry("recommendations/i-run-this-show-57f17118fe51-original.mp3", "qingfeng/recommendation-samples/20261119/original/57f17118fe51/i-run-this-show-57f17118fe51-original.mp3"),
        Map.entry("recommendations/i-run-this-show-3c234aa9e239-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/3c234aa9e239/i-run-this-show-3c234aa9e239-preview-128.mp3"),
        Map.entry("recommendations/i-run-this-show-568bd52479f8-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/568bd52479f8/i-run-this-show-568bd52479f8-cover.jpg"),
        Map.entry("recommendations/light-it-up-93b6e9cbb33d-original.mp3", "qingfeng/recommendation-samples/20261119/original/93b6e9cbb33d/light-it-up-93b6e9cbb33d-original.mp3"),
        Map.entry("recommendations/light-it-up-14f42b2a754b-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/14f42b2a754b/light-it-up-14f42b2a754b-preview-128.mp3"),
        Map.entry("recommendations/light-it-up-65eecb7659b8-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/65eecb7659b8/light-it-up-65eecb7659b8-cover.jpg"),
        Map.entry("recommendations/cant-stop-this-feeling-77ae9f0b28c1-original.mp3", "qingfeng/recommendation-samples/20261119/original/77ae9f0b28c1/cant-stop-this-feeling-77ae9f0b28c1-original.mp3"),
        Map.entry("recommendations/cant-stop-this-feeling-34244d3c6efc-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/34244d3c6efc/cant-stop-this-feeling-34244d3c6efc-preview-128.mp3"),
        Map.entry("recommendations/cant-stop-this-feeling-10ead733a829-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/10ead733a829/cant-stop-this-feeling-10ead733a829-cover.jpg"),
        Map.entry("recommendations/midnight-call-3f55b61098b6-original.mp3", "qingfeng/recommendation-samples/20261119/original/3f55b61098b6/midnight-call-3f55b61098b6-original.mp3"),
        Map.entry("recommendations/midnight-call-8a6cdb33c69e-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/8a6cdb33c69e/midnight-call-8a6cdb33c69e-preview-128.mp3"),
        Map.entry("recommendations/midnight-call-2a951cfbf59c-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/2a951cfbf59c/midnight-call-2a951cfbf59c-cover.jpg"),
        Map.entry("recommendations/summer-on-repeat-43d1d5b73d13-original.mp3", "qingfeng/recommendation-samples/20261119/original/43d1d5b73d13/summer-on-repeat-43d1d5b73d13-original.mp3"),
        Map.entry("recommendations/summer-on-repeat-68e4b531c543-preview-128.mp3", "qingfeng/recommendation-samples/20261119/audio/68e4b531c543/summer-on-repeat-68e4b531c543-preview-128.mp3"),
        Map.entry("recommendations/summer-on-repeat-d8a226ab9537-cover.jpg", "qingfeng/recommendation-samples/20261119/cover/d8a226ab9537/summer-on-repeat-d8a226ab9537-cover.jpg"));

    public static Optional<String> coverPath(String id) {
        var versioned = "sample-" + id + "-v1-cover.jpg";
        if (OBJECTS.containsKey(versioned)) return Optional.of("/media/" + versioned);
        if (id.startsWith("nyc-summit-")) {
            return hashedCoverPath(id + "-artwork").or(() -> hashedCoverPath(id));
        }
        return hashedCoverPath(id);
    }

    private static Optional<String> hashedCoverPath(String id) {
        var hashed = java.util.regex.Pattern.compile("recommendations/" + java.util.regex.Pattern.quote(id) + "-[0-9a-f]{12}-cover\\.jpg");
        return OBJECTS.keySet().stream().filter(name -> hashed.matcher(name).matches()).sorted()
                .findFirst().map(name -> "/media/" + name);
    }

    public static Optional<String> objectKey(String filename) {
        return Optional.ofNullable(OBJECTS.get(filename));
    }

    public static Optional<String> originalAudioPath(String id) {
        var hashed = java.util.regex.Pattern.compile("recommendations/" + java.util.regex.Pattern.quote(id)
                + "-[0-9a-f]{12}-original\\.mp3");
        return OBJECTS.keySet().stream().filter(name -> hashed.matcher(name).matches()).sorted()
                .findFirst().map(name -> "/media/" + name);
    }
}
