-- Leave headsets, music, the desktop ringtone and every other application on the regular policy.
-- The daemon opens a dedicated PipeWire client for the duration of a desktop call.
local linking = require ("linking-utils")
local log = Log.open_topic ("s-phonebridge-call")
local paused = {}
local pattern = "^phonebridge%.call%-owner%.(%x%x%x%x%x%x%x%x%x%x%x%x)$"

local function lookup_owner (source)
  local owner
  for object in source:call ("get-object-manager", "client"):iterate () do
    local name = object.properties ["application.name"] or ""
    local match = object.properties ["application.id"] == "dev.localworkbench.PhoneBridge.CallOwner" and name:match (pattern)
    if match then
      if owner and owner ~= match:upper () then return nil end
      owner = match:upper ()
    end
  end
  return owner
end

SimpleEventHook {
  name = "phonebridge/call-owner-changed",
  interests = { EventInterest {
    Constraint { "event.type", "c", "client-added", "client-removed" },
    Constraint { "application.name", "matches", "phonebridge.call-owner.*", type = "pw" },
  } },
  execute = function (event)
    log:info ("Selected call audio changed")
    event:get_source ():call ("schedule-rescan", "linking")
  end,
}:register ()

SimpleEventHook {
  name = "phonebridge/drop-removed-call-link",
  interests = { EventInterest {
    Constraint { "event.type", "=", "session-item-removed" },
    Constraint { "event.session-item.interface", "=", "link" },
  } },
  execute = function (event) paused[event:get_subject ().id] = nil end,
}:register ()

SimpleEventHook {
  name = "phonebridge/select-call-audio",
  before = "linking/prepare-link",
  interests = { EventInterest { Constraint { "event.type", "=", "select-target" } } },
  execute = function (event)
    local source, objects, item = linking:unwrap_select_target_event (event)
    local node = item:get_associated_proxy ("node")
    if not node then return end
    local props = node.properties
    if props ["api.bluez5.profile"] ~= "headset-audio-gateway" then return end
    local class = props ["media.class"]
    if class ~= "Stream/Output/Audio" and class ~= "Stream/Input/Audio" then return end
    local address = (props ["api.bluez5.address"] or ""):upper ()
    if not address:match ("^%x%x:%x%x:%x%x:%x%x:%x%x:%x%x$") then return end
    local owner = lookup_owner (source)
    local wait = owner and address:gsub (":", "") ~= owner
    -- Preserve the session manager's link and original target. Only its audio ports
    -- are disconnected. Newly arriving competing streams wait for ordinary target selection.
    for link in objects:iterate {
      type = "SiLink", Constraint { "main.item.id", "=", item.id },
    } do
      if wait and (link:get_active_features () & Feature.SessionItem.ACTIVE) ~= 0 then
        paused[link.id] = true
        link:deactivate (Feature.SessionItem.ACTIVE)
      elseif not wait and paused[link.id] then
        paused[link.id] = nil
        link:activate (Feature.SessionItem.ACTIVE)
      end
    end
    if wait then event:stop_processing () end
  end,
}:register ()
