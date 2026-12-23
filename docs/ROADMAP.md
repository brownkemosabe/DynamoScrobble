# Roadmap: recommendations and what comes next

Planned work, in priority order, with the reasoning. Nothing here is promised. Items move to [CHANGELOG.md](../CHANGELOG.md) when they ship, and abandoned ideas go to [HISTORY.md](../HISTORY.md) with the reason.

Principles that every item must respect: open data only (MusicBrainz, Discogs, ListenBrainz, bundled files; Last.fm is send-only), no account of our own, no run-time generated blurbs, no inferring identity from names or photos, and a refresh that stays near a minute and within each service's rate limits.

## How we decided this
Recommendation ideas were reviewed by three independent, Claude-based reviewers written in the style of well-known music critics (a record-collector interviewer, a critic focused on who is centred and who is missing, and a writer focused on the recording and the act of listening). They are style emulations, not the real people. Reviews found real gaps, and a separate blind code review found real bugs. See HISTORY.md, section 1.8.

We also compared our Discover rows with another service's "recommended for today" shelf, using a real listener's data. Findings that shaped the plan:
- That shelf stayed inside **one taste facet** (the listener's most-played recent style) and went deep: full albums, one per artist, a lineage of contemporaries and sidemen, and one modern record as a bridge. It gave no reason.
- Our rows are better at **explaining themselves** ("sits between", "because you played") and at mixing facets, but weaker at **exploring neighbouring genres** and at **lineage** (who played with whom).
- Result: Genre Drift shipped in v0.437. The rest is below.

## Next (small, low risk)
1. **Labels from the listener's own plays** instead of a fixed list of seven labels (the fixed list is a canon in disguise).
2. **Sleeve-note line from real facts only** (recording year, studio, label, players); nothing when there are no facts.
3. **Reasons that cite one verifiable fact**, such as shared players with an artist you play, instead of a genre label.
4. **Honest short-row note** instead of padding a row to 20.
5. **Hide signals**: hiding a record lightly demotes its artist; three hides demote the artist and its tag cluster; a hidden-artists view allows undo.

## Today in Music History: second source (planned for the next release)
- **Shipped in 0.440:** onthisday.com/music day lists (events) feed the lane alongside Wikipedia, with type labels, up to 12 entries a day and a source link on each card. Still to do: births and deaths from the music-only list, thisdayinmusic.com and thecurrent.org, corroboration, and MusicBrainz release anniversaries.
- **Aim:** every Today in Music History entry is corroborated by a second, music-only source, and each card links to its source page.
- **Candidate sources:** MusicBrainz first-release dates, thisdayinmusic.com, onthisday.com/music and thecurrent.org/today-in-music-history. These cover music only, so they are a safer base than a general encyclopaedia feed.
- **Use:** music-only sources become the primary feed, with Wikipedia kept to corroborate and fill gaps (an entry only Wikipedia offers ranks lower). Add "released on this day" albums, and open the source page from the card.
- **To settle before building:** which access method each source offers (feed, API or link-out), and its genre coverage.
- **Check:** run the 366-day stress test against the combined result before release.

## Then (medium)
6. **Top-up for short rows**: widen the source, borrow from a neighbouring row, never pad with random picks. Twenty is a ceiling, not a target.
7. **Recent versus lifetime seeds**: recent plays feed "Because you listen"; lifetime favourites feed "Recommended artists".
8. **Listening-arc ordering** of each row: a near-known opener, one stranger around position three or four, no two same-decade picks in a row, a "Start here" badge.
9. **Obscurity ladder** using the gateway and deep tiers already in the bundled lists.
10. **Richer record facts** (producer, engineer, studio, recording date, pressing) from Discogs, cached per record.
11. **"Listen in this order"** on artist sheets, from the bundled tiers; a track is named only when MusicBrainz returns it.

## Later (larger)
12. **Lineage row**, "in <artist>'s circle": MusicBrainz artist relations and recording credits plus similar artists, full albums via release groups, one modern bridge record. Do not rank by credit count alone.
13. **Facet rows**: one coherent row per taste facet (the top three in the last 30 days).
14. **Canon as a seed, not a gate**: about one in three new artist picks comes from the listener's own graph, outside the bundled lists.
15. **Country and scene spread** as a soft cap per row, using MusicBrainz area. No quotas by person, no "diverse" badge.
16. **Canon audit script**: counts of the bundled lists by country and decade, for auditing only.

## Other ideas on hold
- Share cards, milestones, ratings and tags, editing a play, regex clean-up rules, tablet layouts, more sources.
- Playlists: covers built from the songs, and sorting by era or genre.
- A third scrobble destination (dropped for now; see HISTORY.md, section 3).
- A real release signing key (needs a one-time uninstall; only before 1.0, with a backup path).
