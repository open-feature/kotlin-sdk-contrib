internal const val UNKNOWN_FIELDS_RESPONSE_PAYLOAD = """
{
  "flags": [
    {
      "key": "discount-banner",
      "value": true,
      "reason": "TARGETING_MATCH",
      "variant": "enabled"
    }
  ],
  "eventStreams": [
    {
      "type": "sse",
      "url": "https://sse.example.com/event-stream?channels=env_abc123_v1",
      "inactivityDelaySec": 120
    }
  ],
  "metadata": {
    "version": "v12"
  }
}
"""
