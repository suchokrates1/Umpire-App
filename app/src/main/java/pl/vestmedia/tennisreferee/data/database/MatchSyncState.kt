package pl.vestmedia.tennisreferee.data.database

/**
 * What the server has accepted of a finished match kept on the tablet.
 * Old rows are [CONFIRMED]: they were saved before the tablet could ask.
 */
enum class MatchSyncState {
    PENDING,
    CONFIRMED,
    CONFLICT,
    REJECTED,
}
