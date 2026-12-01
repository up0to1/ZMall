import unittest
from unittest.mock import Mock, patch

import pika

from shared.mq_client.consumer import connect_while_running


class MqStartupRetryTests(unittest.TestCase):
    @patch("shared.mq_client.consumer.time.sleep")
    def test_broker_unavailable_at_start_can_recover(self, sleep):
        transport = Mock()
        transport.connect.side_effect = [OSError("DNS unavailable"), pika.exceptions.AMQPConnectionError(), None]

        self.assertTrue(connect_while_running(transport, lambda: True))
        self.assertEqual(transport.connect.call_count, 3)
        self.assertEqual(sleep.call_count, 2)

    @patch("shared.mq_client.consumer.time.sleep")
    def test_shutdown_prevents_another_connection_attempt(self, sleep):
        transport = Mock()
        transport.connect.side_effect = OSError("DNS unavailable")
        running = Mock(side_effect=[True, False])

        self.assertFalse(connect_while_running(transport, running))
        transport.connect.assert_called_once()


if __name__ == "__main__":
    unittest.main()
