# Android collection API migration

Personal collection definitions, groups, ordering, and membership mutations use
`/api/v2` through the existing API contract gate and problem decoder. Collection
lists decode the required `items` envelope and retain `groups`. IDs remain strings.

The shared API and repository expose:

- List and create collections; canonical collection reads, PATCH updates, moves,
  and DELETE.
- Create groups; canonical group reads, PATCH updates, and DELETE.
- Canonical collection, group, and item order reads and guarded PUT writes.
- Membership PUT with a JSON `position` value and membership DELETE.
- Collection capabilities, including store-dependent group and item-order support.

Editing requires a `CollectionEditor` returned by a canonical read. It retains the
strong ETag and captured authentication scope. Callers pass that same snapshot to
writes; list refreshes do not replace it. A changed viewer fails before sending.
A 412 returns a conflict message and preserves the original snapshot. Reload is an
explicit caller action. Order snapshots with `has_more` cannot be submitted as a
complete order. Moving to Ungrouped sends an explicit JSON null. PATCH no longer
sends the create-only `collection_type` field.

The phone Collections page, opened from the For You menu, makes empty manual
collections. If a create loses its response, the list is read again before another
create. A new collection with the same name counts as the one just made. This makes
a duplicate less likely but can't rule one out: the create may still finish after
that read, and v2 has no request ID to match it by.

The phone collection page offers Rename and Delete when the active profile made
the collection. Each dialog fetches a canonical snapshot before it can write. After
a conflict or a lost response, it keeps the typed name and offers Retry, which
fetches a new snapshot before another write. The server's `not_found` counts as
deleted; a bare 404, such as a proxy's during a restart, does not. Collections shared by another profile, server collections, and
collections opened from a library's Collections tab have no management actions.
The TV collection page stays browse-only: its deletion handler is not wired up.
Future optional actions must be gated with collection capabilities.

Hydrated personal collection browsing uses `/api/v2/catalog` with
`source=user_collection`, the collection ID, a bounded limit, and opaque cursor
continuation. It sends no offset or sort override. Each continuation carries its
collection, page size, and viewer scope; a changed viewer fails before sending.
Invalid continuation requires explicit reload and never silently starts over or
appends a first page. Phone and TV cancel superseded page loads and retain existing
items on failure while showing the reload action. TV filtering does not affect
cursor advancement. Regular library-collection browsing now uses the shared catalog v2 adapter
described in `catalog-api-v2.md`. The v2 membership GET returns join records rather than catalog cards.

No mutation adds automatic replay or fallback to v1. The existing authentication
refresh behavior is unchanged. Successful empty 204 responses are accepted by the
shared v2 decoder as Unit.

Validation uses `CollectionsV2Test` and the phone's `ManageCollectionTest`, plus Kotlin
compilation for phone and TV. The tests cover a create that is never sent twice, edits kept to the viewer's own manual
collections, canonical ETags and conflict preservation, missing validators, oversized
order refusal and lost-viewer rejection. Live server/device interaction is not verified
by these mock-transport tests.
