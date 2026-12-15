package de.cmdjulian.kirc.image

import java.util.HexFormat

/**
 * A 220-byte zstd frame with a corrupt Huffman table (one byte of a valid frame changed, found by fuzzing): the
 * aircompressor decoder fails on it with an [ArrayIndexOutOfBoundsException] in `Huffman.readTable`, not with its
 * `MalformedInputException`.
 */
internal object CorruptZstd {
    val huffmanTable: ByteArray = HexFormat.of().parseHex(
        "28b52ffd642c00750600c692328880c10289df58eb3f6da448b8c5c3fc799e777d9b013d2b002c002a00a8f898f9e1495604" +
            "02383219f904fec556f07ff979d95688e18a2f8a9f7d94a7081eb62f4645bdc3580474edb61b12c80eca03d926989f1d3ac7" +
            "98d9f8ea0bb184a4353c0c1bc13367700e2c43ddd84e8703b20f190801ebf6430c5b411fc270fa9342b1709e76815bd24a17" +
            "c992a4bc10741a835ce0cd9ecaf9e327c7eddef005434b9407016c48285d4387cb1d346702b9b0f9579c4619ceb9180ea624" +
            "61016162cf64f783d947ec23719c02005ff398cc",
    )
}
