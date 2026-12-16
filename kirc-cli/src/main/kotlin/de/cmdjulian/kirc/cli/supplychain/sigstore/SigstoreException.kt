package de.cmdjulian.kirc.cli.supplychain.sigstore

/** A signature, certificate or log entry that does not verify or cannot be read, with the reason shown to the user. */
internal class SigstoreException(message: String, cause: Throwable? = null) : Exception(message, cause)
