# Arcus Agent

This contains the code that the Iris v2 or Iris V3 hub runs. Version 1 of the hub was unsupported when Iris was running, and is likewise unsupported under Arcus.

# What's missing

Unfortunately not all of the code that powers the v2/v3 hub is open source. The closed components are the iris2 radio controller jars:

* iris2-zigbee-controller
* iris2-zwave-controller

They can be extracted from a hub and included in the build with `-Pexternal_jars_dir`, in place of the open-source `arcus-zigbee-controller` and `arcus-zw-controller` (a stub). See [docs/agent.md](../docs/agent.md#known-missing-components-closed-source) for the status of each. Since these components are distributed as jar files, it is possible to update parts of the hub without replacing these files short term, but in the interest of a fully open source release, critical components (e.g. zigbee and zwave) should be re-written.
