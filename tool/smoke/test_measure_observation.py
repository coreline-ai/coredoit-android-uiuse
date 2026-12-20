import unittest
from measure_observation import summary


class MetricsTest(unittest.TestCase):
    def test_report_separates_pages_from_model_calls(self):
        report = summary(['{"bytes":7,"elapsedMs":3,"screens":5,"modelCalls":1,"failed":0}',
                          '{"bytes":9,"elapsedMs":6,"screens":0,"modelCalls":0,"failed":1}'])
        self.assertEqual((5,1,0.5,None),(report["screens"],report["modelCalls"],report["failureRate"],report["images"]))

    def test_missing_is_not_zero(self):
        result = summary(['{"bytes":10,"elapsedMs":9}', '{"bytes":8,"elapsedMs":40}'])
        self.assertEqual((18, 40, None), (result["bytes"], result["p95Ms"], result["inputTokens"]))
        with self.assertRaises(ValueError):
            summary(['{"bytes":1,"elapsedMs":2,"text":"private"}'])
