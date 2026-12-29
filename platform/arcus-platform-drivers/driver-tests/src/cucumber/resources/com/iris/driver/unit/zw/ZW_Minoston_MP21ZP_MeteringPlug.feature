@ZWave @Minoston @switch @MP21ZP
Feature: Unit Tests for the ZWMinostonMP21ZPMeteringPlugDriver

    These scenarios test the functionality of the Minoston MP21ZP Mini Smart Plug with power meter driver

    Background:
        Given the ZW_Minoston_MP21ZP_MeteringPlug.driver has been initialized


    @basic
    Scenario: Driver reports capabilities to platform.
        When a base:GetAttributes command is placed on the platform bus
        Then the driver should place a base:GetAttributesResponse message on the platform bus
            And the message's base:caps attribute list should be ['base', 'dev', 'devadv', 'devpow', 'devconn', 'devsettings', 'swit', 'pow']
            And the message's dev:devtypehint attribute should be Switch
            And the message's devadv:drivername attribute should be ZWMinostonMP21ZPMeteringPlugDriver
            And the message's devadv:driverversion attribute should be 2.4
            And the message's devpow:source attribute should be LINE
            And the message's devpow:linecapable attribute should be true
            And the message's devpow:backupbatterycapable attribute should be false
            And the message's swit:state attribute should be OFF
            And the message's pow:wholehome attribute should be false
        Then both busses should be empty


############################################################
# General Driver Tests
############################################################

    @basic @added
    Scenario: Make sure any "time of change" attributes are defaulted when the device is first Added
        When the device is added
        Then the capability devpow:sourcechanged should be recent
            And the capability swit:statechanged should be recent
        Then both busses should be empty

    # Reporting is left at the plug's defaults, so connecting reads the settings and writes nothing
    @basic @connected @timeout
    Scenario: Device reports state when first connected
        When the device is connected
        Then the driver should set timeout at 3 hours
        Then the driver should poll switch_binary.get every 1 hour
        Then the driver should send switch_binary get
        Then the driver should send association set
            And with parameter group 1
            And with parameter node1 1
        Then the driver should send configuration get
            And with parameter param 1
        Then the driver should send configuration get
            And with parameter param 2
        Then the driver should send configuration get
            And with parameter param 3
        Then the driver should send configuration get
            And with parameter param 4
        Then the driver should not send configuration set

    @basic @name
    Scenario Outline: Make sure driver allows device name to be set
        When a base:SetAttributes command with the value of dev:name <value> is placed on the platform bus
        Then the platform attribute dev:name should change to <value>

        Examples:
          | value                    |
          | Plug                     |
          | "Lamp Plug"              |
          | "Tom's Plug"             |
          | "Bob & Sue's Heater"     |


############################################################
# Generic ZWave Driver Tests
############################################################

    Scenario: Make sure driver handles ZWave Plus Info Reports
        When the device response with zwaveplus_info report
            And with parameter zwaveversion 5
            And with parameter roletype 6
            And with parameter nodetype 2
            And send to driver
        Then protocol bus should be empty

    Scenario: Make sure driver handles Device Reset Locally Notification
        When the device response with device_reset_locally notification
            And send to driver
        Then protocol bus should be empty


############################################################
# Switch Tests
############################################################

    @switch
    Scenario Outline: Platform sets the switch state
        When a base:SetAttributes command with the value of swit:state <state> is placed on the platform bus
        Then the driver should send switch_binary set
            And with parameter value <value>
        Then the driver should place a EmptyMessage message on the platform bus
        Then the driver should schedule event DelayedRead
        Then both busses should be empty

        Examples:
          | state | value |
          | ON    |  -1   |
          | OFF   |   0   |

    @switch
    Scenario: The delayed read asks the plug for its state
        When event DelayedRead triggers
        Then the driver should send switch_binary get
        Then protocol bus should be empty

    @switch
    Scenario Outline: Device reports a changed switch state
        Given the capability swit:state is <prev_state>
        When the device response with <type> report
            And with parameter value <value>
            And send to driver
        Then the platform attribute swit:state should change to <new_state>
            And the capability swit:statechanged should be recent
            And the driver should place a base:ValueChange message on the platform bus

        Examples:
          | type          | prev_state | value | new_state |
          | switch_binary | OFF        |   -1  | ON        |
          | switch_binary | ON         |    0  | OFF       |
          | basic         | OFF        |   -1  | ON        |
          | basic         | ON         |    0  | OFF       |

    # The plug only reports power when it changes by its threshold, so OFF clears the reading at once
    @switch @energy
    Scenario Outline: An OFF report clears the power reading and an ON report leaves it alone
        Given the capability swit:state is <prev_state>
            And the capability pow:instantaneous is 42.5
        When the device response with switch_binary report
            And with parameter value <value>
            And send to driver
        Then the capability pow:instantaneous should be <reading>

        Examples:
          | prev_state | value | reading |
          | ON         |    0  |  0.0    |
          | OFF        |   -1  | 42.5    |


############################################################
# Meter Tests
############################################################

    # Scale 116 = precision 3, Watts, 4 byte value
    @energy
    Scenario Outline: Device reports instantaneous power
        Given the capability pow:instantaneous is <init_val>
        When the device response with meter report
            And with parameter MeterType 1
            And with parameter Scale 116
            And with parameter Value1 <Value1>
            And with parameter Value2 <Value2>
            And with parameter Value3 <Value3>
            And with parameter Value4 <Value4>
            And send to driver
        Then the platform attribute pow:instantaneous should change to <reading>
            And the driver should place a base:ValueChange message on the platform bus

        Examples:
          | init_val | Value1 | Value2 | Value3 | Value4 | reading |
          |  6.7     | 0      | 0      | 0      | 0      |  0.0    |
          |  0.0     | 0      | 0      | 0      | 1      |  0.001  |
          |  0.0     | 0      | 1      | 1      | 1      | 65.793  |

    # Scale 100 = precision 3, kWh, 4 byte value; pow:cumulative is in Wh
    @energy
    Scenario Outline: Device reports cumulative energy
        Given the capability pow:cumulative is 0.0
        When the device response with meter report
            And with parameter MeterType 1
            And with parameter Scale 100
            And with parameter Value1 <Value1>
            And with parameter Value2 <Value2>
            And with parameter Value3 <Value3>
            And with parameter Value4 <Value4>
            And send to driver
        Then the platform attribute pow:cumulative should change to <reading>
            And the driver should place a base:ValueChange message on the platform bus

        Examples:
          | Value1 | Value2 | Value3 | Value4 | reading |
          | 0      | 0      | 0      | 1      | 1       |
          | 0      | 0      | 1      | 1      | 257     |
          | 0      | 1      | 1      | 1      | 65793   |

    # MeterType 161 = electric meter with scale bit 2 set: Scale 68 is then Volts and Scale 76 is Amps
    @energy
    Scenario Outline: Voltage and current reports do not change the power readings
        Given the capability pow:instantaneous is 12.5
            And the capability pow:cumulative is 300.0
        When the device response with meter report
            And with parameter MeterType <MeterType>
            And with parameter Scale <Scale>
            And with parameter Value1 0
            And with parameter Value2 1
            And with parameter Value3 212
            And with parameter Value4 192
            And send to driver
        Then the capability pow:instantaneous should be 12.5
            And the capability pow:cumulative should be 300.0
        Then protocol bus should be empty

        Examples:
          | MeterType | Scale | remarks |
          | -95       | 100   | Volts   |
          | -95       | 108   | Amps    |
