package com.openlattice.users

import com.auth0.jwt.algorithms.Algorithm
import com.openlattice.chronicle.configuration.ChronicleJwtClientConfiguration
import java.security.InvalidAlgorithmParameterException

/**
 *
 * @author Matthew Tamayo-Rios &lt;matthew@openlattice.com&gt;
 */

internal fun parseAlgorithm(aac: ChronicleJwtClientConfiguration): Algorithm {
    val algorithm: (ByteArray) -> Algorithm = when (aac.macAlgorithm()) {
        "HS256" -> Algorithm::HMAC256
        "HS384" -> Algorithm::HMAC384
        "HS512" -> Algorithm::HMAC512
        else -> throw InvalidAlgorithmParameterException("Algorithm ${aac.signingAlgorithm} not recognized.")
    }
    return algorithm(aac.secretBytes())
}
