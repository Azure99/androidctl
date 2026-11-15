import json

import pytest

from androidctl import ui_view
from ui_test_support import body_lines, body_metadata, node, observation, one_line, tree


def test_ref_reads_offscreen_subtree_and_zero_area_parent_keeps_visible_child():
    value = {
        "nodes": [
            node("ancestor", "item", "", visible=False, bounds=[0, 100, 100, 100]),
            node("visible", "button", "Visible child", parent="ancestor"),
            node("offscreen", "item", "Offscreen item", visible=False),
            node("detail", "text", "Hidden detail", parent="offscreen", visible=False),
        ]
    }
    assert [item.key for item, _ in ui_view.walk(ui_view.project(value))] == ["visible"]
    local = ui_view.project(value, ref="offscreen")
    assert [item.key for item, _ in ui_view.walk(local)] == ["offscreen", "detail"]
    assert one_line(ui_view.render(local), "item")["name"] == "Offscreen item"
    assert one_line(ui_view.render(local), "text")["name"] == "Hidden detail"


def test_visible_ref_keeps_only_visible_descendants_until_all_is_requested():
    raw = {
        "nodes": [
            node("e1", name="Visible root"),
            node("e2", name="Hidden child", parent="e1", visible=False),
            node("e3", name="Visible grandchild", parent="e2"),
            node("e4", name="Hidden grandchild", parent="e2", visible=False),
        ]
    }
    assert [item.key for item, _ in ui_view.walk(ui_view.project(raw, ref="e1"))] == [
        "e1",
        "e3",
    ]
    for options in ({"all_nodes": True}, {"search": True}):
        assert [
            item.key
            for item, _ in ui_view.walk(ui_view.project(raw, ref="e1", **options))
        ] == ["e1", "e2", "e3", "e4"]
    assert [item.key for item, _ in ui_view.walk(ui_view.project(raw, ref="e2"))] == [
        "e2",
        "e3",
        "e4",
    ]


def test_all_preserves_default_node_fields_and_labeled_platform_actions():
    source = node(
        "e1",
        name="Control",
        tooltipText="Control",
        chromeRole="button",
        resourceId="app:id/control",
        actions=[1, 16, 16908356],
        actionLabels={"2": "Open details"},
    )
    source["view"].update(nameConsumed=True, detail="Control | State | State")
    original = json.dumps(source)
    normal = ui_view.render(ui_view.project({"nodes": [source]}))
    assert normal == ui_view.render(
        ui_view.project({"nodes": [source]}, all_nodes=True)
    )
    attrs = one_line(normal, "button")
    assert "name" not in attrs
    assert attrs["detail"] == "State"
    assert attrs["actions"] == [{"label": "Open details"}]
    assert "tooltipText" not in attrs
    assert "id" not in attrs
    assert json.dumps(source) == original


@pytest.mark.parametrize(
    ("name", "detail", "state", "expected"),
    [
        ("A", "A | Alpha | Beta | Beta", "Beta", "Alpha | Beta"),
        ("Author", "Alpha Beta | Beta", "Beta", "Alpha Beta"),
        ("Alpha Beta", "Beta", None, None),
        ("Author", "Alpha | Beta", "Gamma", "Alpha | Beta | Gamma"),
        ("Author", "Alpha Bet… | Alpha Be…", None, "Alpha Bet… | Alpha Be…"),
        ("Author", "Alpha Bet... | Alpha Be...", None, "Alpha Bet... | Alpha Be..."),
        ("Author", "Beta | Alpha Beta", None, "Beta | Alpha Beta"),
    ],
)
def test_detail_deduplication_uses_literal_containment_and_keeps_raw_facts(
    name, detail, state, expected
):
    source = node("e1", name=name, stateDescription=state)
    source["view"].update(detail=detail, nameConsumed=True)
    raw = {"nodes": [source]}
    original = json.dumps(raw)
    rendered = ui_view.render(ui_view.project(raw, ref="e1"))
    attrs = one_line(rendered, "button")
    assert attrs["name"] == name
    assert attrs.get("detail") == expected
    assert json.dumps(raw) == original


@pytest.mark.parametrize("supported", [False, True])
def test_offscreen_nodes_advertise_reveal_only_when_the_action_is_available(supported):
    source = node(
        "e1",
        "text",
        "Hidden",
        clickable=False,
        visible=False,
        actions=[16908342] if supported else [],
    )
    attrs = ui_view.project({"nodes": [source]}, ref="e1")[0].attributes
    assert ("reveal" in attrs.get("actions", [])) is supported
    assert (attrs.get("ref") == "e1") is supported


def test_find_folds_only_empty_ancestors_and_keeps_content_click_scroll_and_context():
    # UiSemantics.role projects passive LinearLayout/ViewGroup nodes as text.
    wrappers = [
        node(
            f"e{index}",
            "text",
            "",
            parent=f"e{index - 1}" if index > 1 else None,
            className="android.widget.LinearLayout"
            if index % 2
            else "android.view.ViewGroup",
            clickable=False,
            actions=[],
        )
        for index in range(1, 7)
    ]
    raw = {
        "nodes": [
            *wrappers,
            node("e7", "text", "Folder", parent="e6", heading=True, clickable=False),
            node(
                "e8",
                "image",
                "",
                parent="e7",
                className="android.widget.ImageView",
                clickable=False,
            ),
            node("e9", "button", "", parent="e8"),
            node(
                "e10",
                "scroll",
                "",
                parent="e9",
                clickable=False,
                scrollable=True,
                actions=[4096],
            ),
            node(
                "e11",
                "text",
                "",
                parent="e10",
                className="android.view.ViewGroup",
                clickable=False,
            ),
            node("e12", name="Needle", parent="e11"),
            node(
                "e13",
                "text",
                "",
                parent="e11",
                className="android.view.ViewGroup",
                clickable=False,
            ),
        ]
    }
    original = json.dumps(raw)
    normal, count = ui_view.observation_nodes(raw, query="Needle")
    assert count == 1
    assert [node.key for node, _ in ui_view.walk(normal) if node.key] == [
        "e7",
        "e8",
        "e9",
        "e10",
        "e12",
    ]
    contextual, _ = ui_view.observation_nodes(raw, query="Needle", context=1)
    assert [node.key for node, _ in ui_view.walk(contextual) if node.key] == [
        "e7",
        "e8",
        "e9",
        "e10",
        "e12",
        "e13",
    ]
    matched_heading, count = ui_view.observation_nodes(raw, query="Folder")
    assert count == 1
    assert [node.key for node, _ in ui_view.walk(matched_heading) if node.key] == ["e7"]
    assert json.dumps(raw) == original


@pytest.mark.parametrize("dash", ["-", "‐", "‑", "–", "—", "\U00010ead"])
def test_reading_normalization_matches_unicode_dash_punctuation(dash):
    assert ui_view.folded(f"Target{dash}Name") == "target name"
    assert ui_view.folded("Target/Name") == "target/name"


@pytest.mark.parametrize("options", [{}, {"all_nodes": True}, {"query": "Choose"}])
def test_sparse_reading_uses_defaults_without_rewriting_raw_facts(options):
    source = node(
        "e1",
        "checkbox",
        "Choose",
        checkable=True,
        actions=[16, 16, 268435456],
        actionLabels={"0": "", "2": "分享"},
    )
    for field in ("visible", "enabled", "unavailable"):
        del source[field]
    value = tree()
    value["nodes"] = [source]
    original = json.dumps(value)
    elements, _ = ui_view.observation_nodes(value, **options)
    attrs = one_line(ui_view.render(elements), "checkbox")
    assert attrs["checked"] == "false"
    assert attrs["actions"] == [
        {"label": "分享"},
    ]
    assert not {"disabled", "offscreen", "unreadable"} & attrs.keys()
    assert json.dumps(value) == original


def test_only_toast_text_is_printed_without_changing_cached_event_facts():
    value = observation(tree())
    source_nodes = ui_view.project(value["tree"])
    missing = ui_view.render(ui_view.screen(value, source_nodes))
    assert not any(role in {"events", "event"} for role, _ in body_lines(missing))
    recent = {
        "state": "available",
        "range": {"startExclusive": 1, "endInclusive": 3},
        "retained": {"evictedThrough": 1},
        "incomplete": True,
        "events": [
            {"seq": 2, "kind": "toast", "text": ["Saved"], "contentState": "available"},
            {"seq": 3, "kind": "pane", "contentState": "protected"},
        ],
    }
    value["windows"]["recentEvents"] = recent
    projected = ui_view.screen(value, source_nodes)
    assert [node.key for node in projected if node.key is not None] == [
        node.key for node in source_nodes
    ]
    assert all(
        node.key is None and not node.target
        for node in projected
        if node.role in {"events", "event"}
    )
    rendered = ui_view.render(projected)
    assert one_line(rendered, "toast")["text"] == ["Saved"]
    assert not any(
        role == "event" and attrs["seq"] == 3 for role, attrs in body_lines(rendered)
    )
    assert recent["events"][1]["contentState"] == "protected"
    assert "seq=" not in rendered
    assert "retained=" not in rendered
    recent["events"] = []
    recent["incomplete"] = False
    assert not any(
        node.role in {"events", "event"} for node in ui_view.screen(value, [])
    )
    recent["events"] = [{"seq": 4, "description": "New pane"}]
    assert "New pane" not in ui_view.render(ui_view.screen(value, []))


def test_optional_metadata_is_readable_without_replacing_names_or_find_fields():
    metadata = {
        "roleDescription": "Context-specific control",
        "paneTitle": "Order options",
        "tooltipText": "Change options",
        "chromeRole": "link",
        "targetUrl": "https://example.test/options",
        "heading": True,
        "dataSensitive": True,
    }
    value = node(
        "e1", name="Options", collectionItemInfo={"heading": False}, **metadata
    )
    elements = ui_view.project({"nodes": [value]})
    assert elements[0].attributes == {
        "ref": "e1",
        "name": "Options",
        "clickable": True,
        **{key: value for key, value in metadata.items() if key != "chromeRole"},
    }
    assert one_line(ui_view.render(elements), "button") == elements[0].attributes
    assert value["collectionItemInfo"]["heading"] is False
    assert ui_view.find(elements, "options") == elements
    assert ui_view.find(elements, "Context-specific control") == []
    assert ui_view.find(elements, "https://example.test/options") == []


def test_optional_defaults_keep_empty_layouts_folded_and_gaps_stay_unknown():
    layout = node(
        "layout",
        role="text",
        name="",
        clickable=False,
        actions=[],
        roleDescription=None,
        paneTitle="",
        tooltipText=None,
        chromeRole="",
        targetUrl=None,
        heading=False,
        dataSensitive=False,
    )
    child = node("child", parent="layout")
    source = {"nodes": [layout, child]}
    assert [element.key for element in ui_view.project(source)] == ["child"]
    assert layout["heading"] is False
    assert layout["dataSensitive"] is False
    assert layout["roleDescription"] is None
    assert layout["paneTitle"] == ""

    layout["tooltipText"] = "Panel explanation"
    elements = ui_view.project(source)
    assert elements[0].attributes == {"tooltipText": "Panel explanation"}
    assert elements[0].children[0].key == "child"
    layout["tooltipText"] = None
    layout["dataSensitive"] = None
    layout["unavailable"] = [{"field": "dataSensitive", "reason": "Read failed"}]
    assert ui_view.project(source)[0].attributes == {"unreadable": True}


def test_effective_heading_does_not_guess_from_a_nested_fact_after_read_failure():
    value = node(
        "e1",
        heading=None,
        collectionItemInfo={"heading": True},
        unavailable=[{"field": "heading", "reason": "Read failed"}],
    )
    attrs = ui_view.attributes(value, boxes=False)
    assert "heading" not in attrs
    assert attrs["unreadable"] is True
    assert value["collectionItemInfo"]["heading"] is True


def test_lines_keep_body_context_raw_states_and_readable_entities():
    tree = {
        "scope": [{"window": 12, "package": "example.shop", "state": "full"}],
        "windows": [{"id": 12, "title": "Cart"}],
        "keyboard": "shown",
        "nodes": [
            node("e15"),
            node("e16", "text", "Order <19 > 2", clickable=False),
            node("e17", "checkbox", "Options", checkable=True, checked="mixed"),
            node(
                "e18",
                "textbox",
                "Password",
                editable=True,
                password=True,
                text="exposed",
                focused=True,
            ),
        ],
    }
    rendered = ui_view.render(ui_view.screen(observation(tree), ui_view.project(tree)))
    screen = body_lines(rendered)
    assert one_line(screen, "screen") == {
        "app": "example.shop",
        "title": "Cart",
        "keyboard": "shown",
    }
    assert one_line(screen, "button") == {
        "ref": "e15",
        "name": "Pay & finish",
        "clickable": True,
    }
    assert one_line(screen, "text") == {"name": "Order <19 > 2"}
    assert one_line(screen, "checkbox")["checked"] == "mixed"
    assert one_line(screen, "textbox")["value"] == "exposed"
    assert "Order <19 > 2" in rendered
    assert len(ui_view.find(ui_view.project(tree), "Pay &amp; finish")) == 1


@pytest.mark.parametrize("checked", ["97", None])
def test_unknown_checked_value_stays_unreadable(checked):
    value = node("e1", "checkbox", "Option", checkable=True, checked=checked)
    attrs = ui_view.attributes(value, boxes=False)
    assert attrs["unreadable"] is True
    assert "checked" not in attrs


@pytest.mark.parametrize("model", ["binary", "triState", "other", None])
def test_checkable_model_omits_only_reported_tri_state_default(model):
    value = node(
        "e1", "checkbox", "Option", checkable=True, checked="mixed", checkedModel=model
    )
    attrs = ui_view.attributes(value, boxes=False)
    assert attrs.get("checkedModel") == (None if model == "triState" else model)
    assert attrs["checked"] == "mixed"


def test_deep_lines_limit_whitespace_and_report_actual_depth():
    root = ui_view.ProjectionNode("e0", "item", {"name": "root"})
    current = root
    for index in range(1, 41):
        child = ui_view.ProjectionNode(
            f"e{index}",
            "item",
            {"name": f"row {index}", "ref-unavailable": "incomplete"},
        )
        current.children.append(child)
        current = child
    rendered = ui_view.render([root])
    decoded = body_lines(rendered)
    assert len(decoded) == 41
    assert [attrs["name"] for _, attrs in decoded] == ["root"] + [
        f"row {index}" for index in range(1, 41)
    ]
    assert decoded[-1][1]["depth"] == 40
    assert rendered.splitlines()[1].startswith(' item "row 1"')
    assert max(len(line) - len(line.lstrip()) for line in rendered.splitlines()) == 16


def test_projection_keeps_named_target_when_only_details_are_incomplete():
    target = node("e1")
    target["view"]["detailComplete"] = False
    attrs = ui_view.attributes(target, boxes=False)
    assert attrs == {
        "ref": "e1",
        "name": "Pay & finish",
        "clickable": True,
        "unreadable": True,
    }
    target["refAvailable"] = False
    target["refReason"] = "Selection identity is not unique"
    attrs = ui_view.attributes(target, boxes=False)
    assert "ref" not in attrs
    assert attrs["ref-unavailable"] == "Selection identity is not unique"
    assert attrs["name"] == "Pay & finish"


@pytest.mark.parametrize("clickable", [False, True])
def test_named_platform_actions_expose_targets_even_when_clickable(clickable):
    target = node(
        "e1",
        "text",
        "",
        clickable=clickable,
        enabled=False,
        resourceId="example:id/panel",
        actions=[262144, 1048576, 33554433],
    )
    attrs = ui_view.attributes(target, boxes=False)
    assert attrs == {
        "ref": "e1",
        "actions": ["expand", "dismiss", {"name": "action-2000001"}],
        "id": "panel",
        "disabled": True,
        **({"clickable": True} if clickable else {}),
    }
    target.update(refAvailable=False, refReason="incomplete")
    attrs = ui_view.attributes(target, boxes=False)
    assert attrs["ref-unavailable"] == "incomplete"
    assert "ref" not in attrs
    target.update(
        clickable=False,
        actions=[33554433],
    )
    custom = ui_view.attributes(target, boxes=False)
    assert custom["ref-unavailable"] == "incomplete"
    assert custom["actions"] == [{"name": "action-2000001"}]


@pytest.mark.parametrize(
    ("editable", "clickable"),
    [(False, False), (False, True), (True, False)],
)
def test_all_current_actions_are_readable_on_public_targets(editable, clickable):
    target = node(
        "e1",
        editable=editable,
        clickable=clickable,
        longClickable=True,
        actions=[524288, 32, 2097152],
    )
    attrs = ui_view.attributes(target, boxes=False)
    assert attrs["actions"] == ["collapse", "long-click", "fill"]


@pytest.mark.parametrize("focused", [False, True])
@pytest.mark.parametrize("actions", [["focus", "fill", "ime"], [], None])
def test_editable_actions_show_current_facts_without_inventing_capability(
    focused, actions
):
    source = node("e1", "textbox", "Search", editable=True, focused=focused)
    source["actions"] = actions
    attrs = ui_view.attributes(source, all_nodes=False, boxes=False)
    if actions is None:
        assert "actions" not in attrs
    else:
        assert attrs["actions"] == " ".join(actions)
    del source["actions"]
    source["unavailable"] = [{"field": "actions", "reason": "unavailable"}]
    attrs = ui_view.attributes(source, all_nodes=False, boxes=False)
    assert "actions" not in attrs
    assert attrs["unreadable"] == "true"


def test_read_only_matching_keeps_original_values_and_scroll_facts():
    source = node(
        "e1",
        "checkbox",
        "\uff26\uff2f\uff2f\u00a0-\tStra\u00dfe",
        checkable=True,
        checked="false",
        checkedModel="binary",
        stateDescription="Partly selected",
        actions=[16908345, 16908346, 16908360, 16908358],
    )
    elements = ui_view.project({"nodes": [source]})
    assert ui_view.find(elements, "foo strasse") == elements
    assert elements[0].attributes["name"] == source["view"]["name"]
    assert elements[0].attributes["checked"] == "false"
    assert elements[0].attributes["checkedModel"] == "binary"
    assert elements[0].attributes["stateDescription"] == "Partly selected"
    assert "detail" not in elements[0].attributes
    assert ui_view.find(elements, "partly selected") == elements
    assert elements[0].attributes["scroll"] == "down left page-up page-left"


def test_noncheckable_state_description_remains_searchable_detail():
    source = node("e1", "text", "Progress", stateDescription="Almost complete")
    elements = ui_view.project({"nodes": [source]})
    assert elements[0].attributes["detail"] == "Almost complete"
    assert ui_view.find(elements, "almost complete") == elements


def test_render_keeps_visible_children_and_targets_after_long_attributes():
    tree = {
        "scope": [{"window": 1, "state": "full"}],
        "windows": [{"id": 1}],
        "keyboard": "hidden",
        "nodes": [
            node("e1", name="Pay", visible=False),
            node("e2", name="Pay", parent="e1"),
            node("e3", name="Long & < " * 2000),
            node("e4", name="Pay", parent="e3"),
            node("e5", name="Pay"),
        ],
    }
    text = ui_view.render(ui_view.screen(observation(tree), ui_view.project(tree)))
    records = body_lines(text)
    assert {attrs["ref"] for kind, attrs in records if kind == "button"} == {
        "e2",
        "e3",
        "e4",
        "e5",
    }
    assert one_line(records, "button", ref="e3")["name"] == "Long & < " * 2000


def test_platform_details_survive_absorption_without_retaining_empty_layouts():
    data = tree()
    item = data["nodes"][0]
    item.update(
        error="Address is incomplete",
        contentInvalid=True,
        rangeInfo={"type": 0, "min": 0, "max": 100, "current": 35},
        collectionItemInfo={"rowIndex": 1, "rowSpan": 1, "columnIndex": -1},
    )
    item["view"]["nameConsumed"] = True
    item["unavailable"] = [{"field": "error", "reason": "truncated"}]
    element = ui_view.project(data)[0]
    assert element.attributes["error"] == "Address is incomplete"
    assert element.attributes["contentInvalid"] is True
    assert element.attributes["rangeCurrent"] == 35
    assert element.attributes["rangeMax"] == 100
    assert element.attributes["rowIndex"] == 1
    assert element.attributes["columnIndex"] == -1
    assert "rowSpan" not in element.attributes
    assert element.attributes["unreadable"] is True
    assert element.attributes == one_line(ui_view.render([element]), element.role)
    item.update(
        error=None, contentInvalid=False, rangeInfo=None, collectionItemInfo=None
    )
    item["unavailable"] = []
    attrs = ui_view.attributes(item, boxes=False)
    assert "error" not in attrs
    assert "contentInvalid" not in attrs


@pytest.mark.parametrize(
    ("collection", "item", "role", "expected"),
    [
        (
            {"rows": -1, "columns": 1, "selectionMode": 0},
            {"rowIndex": 0, "rowSpan": 1, "columnIndex": -1, "columnSpan": 1},
            "textbox",
            {"rows": -1, "columns": 1, "rowIndex": 0, "columnIndex": -1},
        ),
        (
            {"rows": 0, "columns": 0, "selectionMode": 2},
            {"rowIndex": -2, "rowSpan": 0, "columnIndex": 0, "columnSpan": -3},
            "button",
            {
                "rows": 0,
                "columns": 0,
                "selectionMode": 2,
                "rowIndex": -2,
                "rowSpan": 0,
                "columnIndex": 0,
                "columnSpan": -3,
            },
        ),
        (
            None,
            {"rowIndex": 2, "rowSpan": 3, "columnSpan": 2},
            "item",
            {"rowIndex": 2, "rowSpan": 3, "columnSpan": 2},
        ),
        (
            {"selectionMode": 0},
            {"rowSpan": 1, "columnSpan": 1},
            "text",
            {"selectionMode": 0, "rowSpan": 1, "columnSpan": 1},
        ),
        (
            {"rows": None, "columns": None},
            {"rowIndex": None, "rowSpan": None},
            "list",
            {},
        ),
        (
            {"columns": -1},
            {"columnIndex": 0},
            "text",
            {"columns": -1, "columnIndex": 0},
        ),
        (None, None, "button", {}),
    ],
)
def test_collection_values_preserve_signed_facts_and_applicable_defaults(
    collection, item, role, expected
):
    value = node(
        "e1",
        role,
        "",
        clickable=False,
        actions=[],
        collectionInfo=collection,
        collectionItemInfo=item,
    )
    elements = ui_view.project({"nodes": [value]})
    if expected:
        assert len(elements) == 1
        assert elements[0].role == role
        assert elements[0].attributes == expected
    else:
        assert elements == []


@pytest.mark.parametrize(
    ("title", "truncated", "incomplete", "root_available"),
    [
        ("Cart", False, False, True),
        ("Cart", True, True, None),
        ("Cart\x00", False, False, None),
        (None, False, False, None),
        ("", False, False, None),
        ("Cart", False, False, False),
    ],
)
def test_window_title_and_type_are_honest_local_facts(
    title, truncated, incomplete, root_available
):
    raw = tree()
    raw["windows"][0].update(title=title, titleTruncated=truncated, type="application")
    if root_available is not None:
        raw["windows"][0]["content"]["state"] = (
            "full" if root_available else "rootUnavailable"
        )
    raw["windows"].append(
        {
            "id": 13,
            "type": "97",
            "title": "Other",
            "content": {"state": "notRead", "packageName": "known.package"},
        }
    )
    screen = ui_view.screen(observation(raw), ui_view.project(raw))
    decoded = body_lines(ui_view.render(screen))
    main = one_line(decoded, "window", id=12)
    other = one_line(decoded, "window", id=13)
    assert (one_line(decoded, "screen").get("titleIncomplete") is True) is incomplete
    assert (main.get("titleIncomplete") is True) is incomplete
    assert "type" not in main
    assert other.get("type") == "97"
    assert "packageName" not in main
    assert other.get("packageName") == "known.package"
    assert one_line(decoded, "screen").get("title") == title
    assert main.get("title") == ("" if title == "" else None)
    assert main.get("content") == (
        "rootUnavailable" if root_available is False else "full"
    )
    assert "rootAvailable" not in main
    assert not raw.get("partial")


def test_selected_title_uses_scope_and_preserves_other_window_facts():
    raw = tree()
    raw["scope"][0]["window"] = 13
    raw["windows"].append(
        {
            "id": 13,
            "title": "Selected",
            "active": False,
            "focused": False,
            "content": {"state": "rootUnavailable", "packageName": "example.shop"},
        }
    )
    records = body_lines(ui_view.render(ui_view.screen(observation(raw), [])))
    assert one_line(records, "screen")["title"] == "Selected"
    assert one_line(records, "window", id=12)["title"] == "Cart"
    assert one_line(records, "window", id=13) == {
        "id": 13,
        "content": "rootUnavailable",
        "selected": True,
    }
    del raw["windows"][1]["title"]
    records = body_lines(ui_view.render(ui_view.screen(observation(raw), [])))
    assert "title" not in one_line(records, "window", id=13)


@pytest.mark.parametrize(
    "value",
    [
        "汉字",
        "café",
        "😀",
        "?>",
        "\0",
        "\x01",
        "\n\r\t",
        "\x85",
        "\u2028",
        "\u2029",
        chr(0xD800),
        chr(0xDFFF),
        "\ufffe",
        "\uffff",
    ],
)
def test_source_line_preserves_capture_characters(value):
    metadata = {"source": {"capture": "输入" + value}, "snapshotFacts": {}}
    header = ui_view.header(metadata)
    assert body_metadata(header) == metadata
    assert "输入" in header
    assert len(header.splitlines()) == 1
    header.encode("utf-8")


def reading_tree():
    data = {
        "nodes": [
            node("root", "list", "Orders", clickable=False),
            node("a", "text", "Before", parent="root", clickable=False),
            node("b", name="Pay", parent="root"),
            node("c", name="Pay later", parent="root"),
            node("d", "text", "After", parent="root", clickable=False),
            node("last", "text", "Footer", clickable=False),
        ]
    }
    return ui_view.project(data)


def test_projection_keeps_passive_keys_without_granting_refs():
    projected = reading_tree()
    assert [
        (item.key, item.attributes.get("ref")) for item, _ in ui_view.walk(projected)
    ] == [
        ("root", None),
        ("a", None),
        ("b", "b"),
        ("c", "c"),
        ("d", None),
        ("last", None),
    ]


def test_find_context_merges_paths_and_preserves_match_count():
    projected = reading_tree()
    matches = ui_view.find(projected, "Pay")
    assert [item.key for item in matches] == ["b", "c"]
    viewed = ui_view.reading_view(projected, matches=matches, context=1)
    assert [item.key for item, _ in ui_view.walk(viewed) if item.key] == [
        "root",
        "a",
        "b",
        "c",
        "d",
    ]
    assert sum(item.role == "omission" for item, _ in ui_view.walk(viewed)) == 1
    parent_match = ui_view.find(projected, "Orders")
    assert [item.key for item in parent_match] == ["root"]
    assert [
        item.key
        for item, _ in ui_view.walk(
            ui_view.reading_view(projected, matches=parent_match)
        )
        if item.key
    ] == ["root"]


def test_find_keeps_deepest_matches_and_ancestors_without_unmatched_descendants():
    raw = tree()
    raw["nodes"] = [
        node("parent", name="Needle"),
        node("child", name="Needle", parent="parent"),
        node("deep", name="Needle", parent="child"),
        node("unrelated", name="Other", parent="deep"),
        node("independent", name="Needle"),
    ]
    elements, count = ui_view.observation_nodes(raw, query="needle")
    body = ui_view.render(elements)
    assert count == 2
    assert one_line(body, "find")["shown"] == 2
    assert [
        attrs["ref"]
        for role, attrs in body_lines(body)
        if role != "omission" and "ref" in attrs
    ] == ["parent", "child", "deep", "independent"]
    assert "Other" not in body


def test_compact_node_quotes_values_and_marks_unknown_clickability_and_long_press():
    source = node(
        "e1",
        name='Name "quoted"\nnext',
        editable=True,
        text="",
        longClickable=True,
        actions=[],
        targetUrl="https://example.test/?q=hello world",
        unavailable=[{"field": "clickable", "reason": "unavailable"}],
    )
    source.pop("clickable")
    body = ui_view.render(ui_view.project({"nodes": [source]}))
    assert len(body.splitlines()) == 1
    assert 'e1 "Name \\"quoted\\"\\nnext"' in body
    attrs = one_line(body, "button")
    assert attrs["value"] == ""
    assert attrs["clickable"] is None
    assert attrs["longClickable"] is True
    assert attrs["targetUrl"] == source["targetUrl"]


@pytest.mark.parametrize("chrome_role", ["link", "custom-role"])
def test_compact_text_keeps_web_roles_without_an_equivalent_printed_fact(chrome_role):
    source = node("e1", "text", "Label", clickable=False, chromeRole=chrome_role)
    body = ui_view.render(ui_view.project({"nodes": [source]}))
    assert one_line(body, "text")["chromeRole"] == chrome_role


def test_depth_and_interactive_report_omissions_without_inventing_refs():
    projected = reading_tree()
    viewed = ui_view.reading_view(projected, interactive=True)
    assert [item.key for item, _ in ui_view.walk(viewed) if item.key] == [
        "root",
        "b",
        "c",
    ]
    omissions = [
        item.attributes for item, _ in ui_view.walk(viewed) if item.role == "omission"
    ]
    assert sum(value["nodes"] for value in omissions) == 3
    assert all(
        "ref" not in value and value["read"] == "snapshot --cached"
        for value in omissions
    )
    viewed = ui_view.reading_view(projected, depth=0)
    assert [item.key for item, _ in ui_view.walk(viewed) if item.key] == [
        "root",
        "last",
    ]
    assert (
        sum(
            item.attributes["nodes"]
            for item, _ in ui_view.walk(viewed)
            if item.role == "omission"
        )
        == 4
    )


def test_character_budget_keeps_whole_lines_and_remaining_count():
    projected = reading_tree()
    first_line = ui_view.node_line(projected[0], 0)
    viewed = ui_view.reading_view(projected, max_chars=len(first_line))
    assert [item.key for item, _ in ui_view.walk(viewed) if item.key] == ["root"]
    omitted = [item for item, _ in ui_view.walk(viewed) if item.role == "omission"]
    assert len(omitted) == 1
    assert omitted[0].attributes["nodes"] == 5
    assert omitted[0].attributes["reason"] == "max-chars"
    assert one_line(ui_view.render(viewed), "list")["name"] == "Orders"
    # A limit smaller than one node still gives an explicit complete omission.
    viewed = ui_view.reading_view(projected, max_chars=1)
    assert len(viewed) == 1
    assert viewed[0].attributes["nodes"] == 6
    assert "ref" not in viewed[0].attributes


@pytest.mark.parametrize("all_nodes", [False, True])
def test_ref_projection_restores_local_consumed_names_and_promotes_visible_children(
    all_nodes,
):
    data = {
        "nodes": [
            node("parent", name="Account | Details"),
            node("hidden", "item", "", clickable=False, visible=False, parent="parent"),
            node("child", "text", "Account", clickable=False, parent="hidden"),
            node("other", "text", "Other", clickable=False, parent="parent"),
        ]
    }
    data["nodes"][2]["view"]["nameConsumed"] = True
    projected = ui_view.project(data)
    assert [item.key for item, _ in ui_view.walk(projected)] == ["parent", "other"]
    local = ui_view.project(data, ref="hidden", all_nodes=all_nodes)
    assert [item.key for item, _ in ui_view.walk(local)] == ["hidden", "child"]
    assert local[0].attributes["offscreen"] is True
    assert local[0].children[0].attributes == {"name": "Account"}


def test_find_omission_covers_consecutive_siblings_as_one_range():
    projected = ui_view.project(
        {"nodes": [node(f"e{index}", name=f"Item {index}") for index in range(100)]}
    )
    viewed = ui_view.reading_view(projected, matches=ui_view.find(projected, "Absent"))
    assert len(viewed) == 1
    assert viewed[0].attributes == {
        "reason": "find",
        "nodes": 100,
        "read": "snapshot e0",
        "ref": "e0",
    }


def test_forest_sections_survive_folded_roots_and_reading_filters():
    first = node("r1", name="", clickable=False, actions=[], windowId=1)
    second = node("r2", name="", clickable=False, actions=[], windowId=2)
    value = tree()
    value["nodes"] = [
        first,
        node("a", parent="r1", name="Alpha", windowId=1),
        second,
        node("b", parent="r2", name="Beta", windowId=2),
    ]
    value["scope"] = [
        {"window": 1, "package": "app", "state": "full"},
        {"window": 2, "package": "ime", "state": "full"},
    ]
    value["selectionScope"] = {"allWindows": True}
    projected, _ = ui_view.observation_nodes(value)
    assert [item.key for item in projected] == ["a", "b"]
    sections = ui_view.content_sections(value, projected)
    assert [
        item.attributes["window"] for item in sections if item.role == "content"
    ] == [1, 2]
    assert [item.key for item in sections if item.key] == ["a", "b"]
    found, count = ui_view.observation_nodes(value, query="Alpha", context=1)
    assert count == 1
    assert "Beta" not in ui_view.render(found)
    assert any(item.role == "omission" and item.window_id == 2 for item in found)
    screen = ui_view.screen(observation(value), projected)
    assert screen[0].attributes.get("app") == ""
    assert ui_view.window(observation(value)) == {}


def test_absent_collection_member_is_a_scope_gap_without_a_fake_window():
    value = tree()
    value["scope"].append(
        {
            "window": 99,
            "package": None,
            "state": "failed",
            "problem": {"code": "windowUnavailable"},
        }
    )
    value["partial"] = True
    records = ui_view.screen(observation(value), [])
    absent = [item for item in records if item.role == "scope"]
    assert [item.attributes["window"] for item in absent] == [99]
    assert absent[0].attributes["problem"]["code"] == "windowUnavailable"
    assert not any(
        item.role == "window" and item.attributes["id"] == 99 for item in records
    )


def test_compact_actions_keep_standard_descriptions_and_custom_short_names():
    source = node(
        "e1",
        actions=[16, 32, 4096, 8192, 16384, 33554433],
        actionLabels={"3": "Previous page", "5": ""},
    )
    original = json.dumps(source)
    for all_nodes in (False, True):
        attrs = ui_view.attributes(source, boxes=False)
        assert attrs["actions"] == [
            "long-click",
            {"name": "scroll-backward", "label": "Previous page"},
            {"name": "copy"},
            {"name": "action-2000001"},
        ]
        assert attrs["scroll"] == "forward backward"
        rendered = ui_view.render(
            ui_view.project({"nodes": [source]}, all_nodes=all_nodes)
        )
        assert one_line(rendered, "button")["actions"] == attrs["actions"]
        assert "+long-click" in rendered
        assert '+scroll-backward="Previous page"' in rendered
        assert 'action-name="action-2000001"' in rendered
    assert json.dumps(source) == original


def test_default_actions_omit_unnamed_platform_advertisements_before_label_gaps():
    omitted = [64, 128, 256, 512, 1024, 2048, 16908343, 16908356, 4]
    source = node(
        "e1",
        actions=[*omitted, 16384, 32768, 65536, 2097152, 16908349, 0x7F090011],
        unavailable=[{"field": "actions[8].label", "reason": "unavailable"}],
    )
    original = json.dumps(source)
    text = ui_view.render(ui_view.project({"nodes": [source]}))
    assert all(f"action-{identifier:x}" not in text for identifier in omitted)
    for name in ("copy", "paste", "cut", "fill", "set-progress", "action-7f090011"):
        assert name in text
    detailed = ui_view.render(ui_view.project({"nodes": [source]}, all_nodes=True))
    assert detailed == text
    assert json.dumps(source) == original


def test_unknown_scroll_label_keeps_its_advertisement_in_rendered_lines():
    source = node(
        "e1",
        actions=[4096, 8192, 16],
        unavailable=[{"field": "actions[1].label", "reason": "IllegalStateException"}],
    )
    original = json.dumps(source)
    rendered = ui_view.render(ui_view.project({"nodes": [source]}))
    attrs = one_line(rendered, "button")
    assert attrs["actions"] == [
        {"name": "scroll-backward"},
    ]
    assert attrs["scroll"] == "forward backward"
    assert attrs["unreadable"] is True
    assert json.dumps(source) == original


def test_context_click_remains_explicit_beside_click_and_long_click():
    source = node("e1", actions=[16, 32, 16908348])
    body = ui_view.render(ui_view.project({"nodes": [source]}))
    attrs = one_line(body, "button")
    assert attrs["clickable"] is True
    assert attrs["actions"] == [
        "long-click",
        {"name": "context-click"},
    ]


def test_web_context_click_is_compact_but_descriptions_and_detailed_actions_remain():
    source = node("e1", chromeRole="button", actions=[16, 16908348])
    assert "context-click" not in ui_view.render(ui_view.project({"nodes": [source]}))
    detailed = ui_view.render(ui_view.project({"nodes": [source]}, all_nodes=True))
    assert "context-click" not in detailed
    source["actionLabels"] = {"1": "Open menu"}
    assert '+context-click="Open menu"' in ui_view.render(
        ui_view.project({"nodes": [source]})
    )


@pytest.mark.parametrize(
    "label", ["Share", "click", "action-10000000", 'A "quoted" label']
)
def test_custom_actions_publish_an_explicit_label_address(label):
    source = node("e1", actions=[16, 268435456], actionLabels={"1": label})
    original = json.dumps(source)
    body = ui_view.render(ui_view.project({"nodes": [source]}))
    assert "action-label=" + ui_view.json_value(label) in body
    assert one_line(body, "button")["actions"] == [{"label": label}]
    assert json.dumps(source) == original


@pytest.mark.parametrize(
    ("labels", "unavailable"),
    [
        ({"1": ""}, []),
        ({}, []),
        ({"0": "Share", "1": "Share"}, []),
        ({"1": "Share"}, [{"field": "actions[0].label", "reason": "truncated"}]),
        ({"1": "Share"}, [{"field": "actions", "reason": "unavailable"}]),
    ],
)
def test_custom_actions_use_short_names_when_labels_cannot_address_them(
    labels, unavailable
):
    source = node(
        "e1", actions=[16, 268435456], actionLabels=labels, unavailable=unavailable
    )
    body = ui_view.render(ui_view.project({"nodes": [source]}))
    assert 'action-name="action-10000000"' in body
    assert "action-label=" not in body


def test_single_window_is_omitted_from_default_but_kept_in_detailed_observations():
    raw = observation(tree())
    original = json.dumps(raw)
    elements = ui_view.project(raw["tree"])
    compact = ui_view.render(ui_view.screen(raw, elements))
    detailed = ui_view.render(ui_view.screen(raw, elements, full_windows=True))
    assert not any(role == "window" for role, _ in body_lines(compact))
    assert one_line(detailed, "window")["id"] == 12
    assert one_line(compact, "screen")["title"] == "Cart"
    assert json.dumps(raw) == original


def test_status_records_keep_named_fields_and_omission_ref_is_not_a_node_ref():
    records = [
        ui_view.ProjectionNode(None, "screen", {"app": "test.app", "title": "Page"}),
        ui_view.ProjectionNode(None, "window", {"id": 7, "active": True}),
        ui_view.omission(2, "find", ref="e1"),
    ]
    assert ui_view.render(records) == (
        'screen app="test.app" title="Page"\n'
        "window id=7 active\n"
        'omission reason="find" nodes=2 read="snapshot e1" ref="e1"\n'
    )


def test_find_searches_consumed_and_offscreen_fields_then_limits_match_groups():
    raw = tree()
    raw["nodes"] = [node(f"e{i}", name="Needle", visible=i % 2 == 0) for i in range(23)]
    raw["nodes"][1]["view"]["nameConsumed"] = True
    raw["nodes"].append(node("child", name="Needle", parent="e0", visible=False))
    source = json.dumps(raw)
    displayed, count = ui_view.observation_nodes(raw, query="needle")
    assert count == 23
    assert displayed[0].attributes == {
        "query": "needle",
        "matches": 23,
        "offscreen": 12,
        "shown": 20,
        "omittedMatches": 3,
        "read": "Repeat this find with --all",
    }
    rows = [entry.attributes for entry, _ in ui_view.walk(displayed) if entry.key]
    assert any(entry.get("ref") == "e1" and entry["offscreen"] for entry in rows)
    assert not any(entry.get("ref") == "e22" for entry in rows)
    expanded, count = ui_view.observation_nodes(raw, query="needle", all_nodes=True)
    assert count == 23
    assert expanded[0].attributes["shown"] == 23
    assert any(entry.key == "e22" for entry, _ in ui_view.walk(expanded))
    budgeted, count = ui_view.observation_nodes(raw, query="needle", max_chars=1)
    assert count == 23
    assert budgeted[0].attributes["shown"] == 0
    assert budgeted[0].attributes["omittedMatches"] == 23
    assert json.dumps(raw) == source


def test_find_zero_matches_distinguishes_uncollected_content_and_unusable_refs():
    raw = tree()
    raw["nodes"] = [
        node(
            "scroll",
            name="Items",
            actions=[4096],
        )
    ]
    missing, count = ui_view.observation_nodes(raw, query="Not loaded")
    assert count == 0
    assert "scroll-until" in missing[0].attributes["read"]
    raw["nodes"].append(
        node(
            "e2",
            name="Remote",
            visible=False,
            refAvailable=False,
            refReason="Identity incomplete",
        )
    )
    found, count = ui_view.observation_nodes(raw, query="Remote")
    assert count == 1
    target = next(entry for entry, _ in ui_view.walk(found) if entry.key == "e2")
    assert target.attributes["ref-unavailable"] == "Identity incomplete"
    assert "ref" not in target.attributes


def test_narrow_unread_edge_windows_are_summarized_but_full_inventory_is_available():
    raw = tree()
    raw["display"] = {"width": 1080, "height": 1920}
    raw["windows"].extend(
        [
            {"id": 13, "type": "system", "bounds": [0, 0, 1080, 70]},
            {"id": 14, "type": "system", "bounds": [0, 1800, 1080, 1920]},
            {"id": 15, "type": "system", "bounds": [100, 400, 900, 500]},
        ]
    )
    sample = observation(raw)
    compact = ui_view.screen(sample, [])
    edge = next(
        record.attributes for record in compact if record.role == "edge-windows"
    )
    assert edge == {
        "count": 2,
        "content": "notRead",
        "windows": [
            {"id": 13},
            {"id": 14},
        ],
    }
    assert [item.attributes["id"] for item in compact if item.role == "window"] == [
        12,
        15,
    ]
    full = ui_view.screen(sample, [], full_windows=True)
    assert [item.attributes["id"] for item in full if item.role == "window"] == [
        12,
        13,
        14,
        15,
    ]
    assert not any(item.role == "artifact" for item in compact)
    del sample["tree"]["display"]
    assert sum(item.role == "window" for item in ui_view.screen(sample, [])) == 4
