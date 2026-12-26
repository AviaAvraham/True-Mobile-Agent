// Kotlin - androidTest/support/TestFixtures.kt - deterministic /models catalog for E2E tests
package com.mobileagent.support

/**
 * `/models` response for [FakeLlmServer.modelsBody], shaped like the real
 * OpenCode Go catalog: three chat models (one free with id suffix, one
 * training-enabled) plus embedding/decision rows the picker must hide.
 */
const val FAKE_MODELS_CATALOG_JSON: String = """
{
  "data": [
    {
      "id": "glm-5.3-flash",
      "name": "GLM-5.3-Flash",
      "type": "chat",
      "capabilities": {
        "tools": {"supported": true},
        "reasoning": {"supported": true, "effort": ["low", "high", "max"]}
      },
      "modalities": {"input": ["text", "image/png"]},
      "cost": {"text": {"input": {"price": 0.15}, "output": {"price": 0.5}}},
      "go": {"training": false}
    },
    {
      "id": "muse-ember-1.1-free",
      "name": "Muse Ember",
      "type": "chat",
      "recommended_api": "responses"
    },
    {
      "id": "beam-contributor",
      "type": "chat",
      "cost": {"text": {"input": {"price": 0}, "output": {"price": 0}}},
      "go": {"training": true}
    },
    {
      "id": "text-embedding-3-small",
      "type": "embedding"
    },
    {
      "id": "jev-1.14",
      "type": "decision",
      "capabilities": {}
    }
  ]
}
"""

/** Prompt/reply pairs used by drawer and jump tests. */
const val PROMPT_DRAWER_ALPHA = "Drawer alpha prompt"
const val REPLY_DRAWER_ALPHA = "Drawer alpha reply"
const val PROMPT_DRAWER_BRAVO = "Drawer bravo prompt"
const val REPLY_DRAWER_BRAVO = "Drawer bravo reply"
