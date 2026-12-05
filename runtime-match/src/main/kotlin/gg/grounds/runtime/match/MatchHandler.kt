package gg.grounds.runtime.match

/**
 * Implemented by the gamemode: build the arena and take the players.
 *
 * The NATS host invokes this callback on its command worker. Schedule effects on live players or
 * ticking worlds on their owning Minestom thread. Unregistered world preparation may run here.
 *
 * Throwing means "I cannot host this match" — [MatchRegistry.accept] treats that as a refusal
 * rather than letting a half-built match get registered.
 */
fun interface MatchHandler {
    fun start(match: PushedMatch)
}
