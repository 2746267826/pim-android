from copy import deepcopy
from importlib.util import module_from_spec, spec_from_file_location
import json
from pathlib import Path
import tempfile
import unittest


spec = spec_from_file_location("inputs", Path(__file__).with_name("module-input.py"))
inputs = module_from_spec(spec)
spec.loader.exec_module(inputs)

labels_spec = spec_from_file_location(
    "contract_labels",
    Path(__file__).parents[1] / "ci" / "contract-labels.py",
)
contract_labels = module_from_spec(labels_spec)
labels_spec.loader.exec_module(contract_labels)


class ModuleInputTests(unittest.TestCase):
    def setUp(self):
        self.directory = inputs.ROOT / "contract"
        self.layout = inputs.load(self.directory / "routing.json")
        self.groups = inputs.operation_files(inputs.ROOT, self.layout)

    def test_committed_operations_are_derived_from_source(self):
        inputs.assert_operation_files(inputs.ROOT / "scripts/contract/operations", self.groups)
        actual = inputs.compose(inputs.locked_documents(self.directory, self.groups))
        self.assertNotIn("../shared.json", json.dumps(actual))
        self.assertNotIn("/api/{path}", actual["paths"])

    def test_changed_shared_definition_fails_to_compose(self):
        docs = deepcopy(inputs.locked_documents(self.directory, self.groups))
        signatures = {}
        for name, view in docs.items():
            for key, schema in view["components"]["schemas"].items():
                if key in signatures:
                    schema["description"] = "Changed shared definition"
                    with self.assertRaisesRegex(inputs.ContractError, "conflicting locked definition"):
                        inputs.compose(docs)
                    return
                signatures[key] = name
        self.fail("Fixture has no shared types")

    def test_fallback_rejected(self):
        with self.assertRaises(inputs.ContractError):
            inputs.route_module(self.layout, "/api/{path}")

    def test_shared_types_have_one_tracked_definition(self):
        types = inputs.tracked_shared(self.directory)["components"]["schemas"]
        self.assertIn("StringApiResponse", types)
        for name in self.groups:
            doc = inputs.load(self.directory / "modules" / f"{name}.json")
            self.assertTrue(types.keys().isdisjoint(doc["components"].get("schemas", {})), name)

    def test_operation_omission_and_stale_operation_fail(self):
        with tempfile.TemporaryDirectory() as temporary:
            location = Path(temporary)
            for name, group in self.groups.items():
                inputs.save(location / f"{name}.json", group)
            name = next(iter(self.groups))
            record = deepcopy(self.groups[name])
            omitted = record["operations"].pop()
            inputs.save(location / f"{name}.json", record)
            with self.assertRaisesRegex(inputs.ContractError, "differ from HTTP declarations"):
                inputs.assert_operation_files(location, self.groups)
            record["operations"].append({**omitted, "path": "/api/v1/stale"})
            inputs.save(location / f"{name}.json", record)
            with self.assertRaisesRegex(inputs.ContractError, "differ from HTTP declarations"):
                inputs.assert_operation_files(location, self.groups)


class ContractLabelClaimTests(unittest.TestCase):
    def routing(self):
        return {
            "schemaVersion": 1,
            "fallbackPath": "/api/{path}",
            "modules": {
                "admin": ["/api/v1/admin"],
                "devices": ["/api/v1/devices"],
                "native-notes": ["/api/v1/native-notes"],
            },
        }

    def test_routing_change_claims_only_changed_modules(self):
        base = self.routing()
        head = deepcopy(base)
        head["modules"]["devices"].append("/api/v1/notifications")

        claims = contract_labels.routing_change_claims(base, head)

        self.assertEqual({"devices"}, claims)
        self.assertEqual({"devices"}, contract_labels.changed_claims(
            ["contract/routing.json"], claims
        ))

    def test_global_routing_fields_claim_every_module(self):
        base = self.routing()
        all_modules = set(base["modules"])
        for field, value in (("schemaVersion", 2), ("fallbackPath", "/api/fallback")):
            head = deepcopy(base)
            head[field] = value
            with self.subTest(field=field):
                self.assertEqual(all_modules, contract_labels.routing_change_claims(base, head))

    def test_unavailable_or_malformed_routing_fails_closed_to_shared(self):
        base = self.routing()

        def unavailable():
            raise OSError("routing source unavailable")

        self.assertEqual(
            {"shared"},
            contract_labels.routing_change_claims_from_sources(unavailable, lambda: base),
        )
        self.assertEqual({"shared"}, contract_labels.routing_change_claims(base, {"modules": []}))
        self.assertEqual({"shared"}, contract_labels.changed_claims(["contract/routing.json"]))

    def test_shared_files_and_module_operation_claims_remain_distinct(self):
        claims = contract_labels.changed_claims([
            "contract/shared.json",
            "contract/locks/shared.json",
            "contract/modules/devices.json",
            "scripts/contract/operations/native-notes.json",
        ])

        self.assertEqual({"shared", "devices", "native-notes"}, claims)

    def test_same_module_collision_and_same_work_order_exception_remain(self):
        current = {
            "html_url": "https://github.com/2746267826/pim-android/pull/207",
            "title": "Fix notification consumer WO-20261230-01",
            "body": "",
            "labels": [{"name": "contract:devices"}],
        }
        other = {
            "html_url": "https://github.com/2746267826/pim-api/pull/999",
            "title": "Update devices contract WO-20261230-02",
            "body": "",
            "labels": [{"name": "contract:devices"}],
        }

        self.assertEqual(
            [(other["html_url"], ["devices"])],
            contract_labels.conflicts(current, {"devices"}, [other]),
        )
        other["title"] = "Update devices contract WO-20261230-01"
        self.assertEqual([], contract_labels.conflicts(current, {"devices"}, [other]))

        current["title"] = "Fix notification consumer WO-20261230-A09"
        other["title"] = "Update devices contract WO-20261230-A09"
        self.assertEqual([], contract_labels.conflicts(current, {"devices"}, [other]))


if __name__ == "__main__":
    unittest.main()
