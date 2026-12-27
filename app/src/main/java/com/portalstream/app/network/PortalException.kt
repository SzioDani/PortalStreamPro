package com.portalstream.app.network

sealed class PortalException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class UserAgentBlocked(
        message: String = "User-Agent non autorizzato o bloccato dal server (HTTP 401/403). Modificalo nelle impostazioni del portale."
    ) : PortalException(message)

    class MaxConnectionsReached(
        message: String = "Troppi utenti connessi contemporaneamente (HTTP 429/458/459/462). La playlist è attualmente in uso su un altro dispositivo."
    ) : PortalException(message)

    class VpnOrSessionBlocked(
        message: String = "Connessione rifiutata dal server (HTTP 424/456). Se il problema persiste prova a cambiare server VPN: il tuo IP potrebbe non essere accettato (geoblocco o sessione invalida)."
    ) : PortalException(message)

    class ServerUnreachable(
        message: String = "Impossibile raggiungere il server. Verifica l'URL, il DNS o la connessione di rete."
    ) : PortalException(message)

    class InvalidCredentials(
        message: String = "Credenziali non valide o MAC Address non registrato sul portale."
    ) : PortalException(message)
}
