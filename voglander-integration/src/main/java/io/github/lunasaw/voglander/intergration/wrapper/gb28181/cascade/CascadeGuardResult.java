package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import jakarta.xml.bind.annotation.XmlAccessType;
import jakarta.xml.bind.annotation.XmlAccessorType;
import jakarta.xml.bind.annotation.XmlElement;
import jakarta.xml.bind.annotation.XmlRootElement;

/** GB/T 28181-2022 A.2.6.2. Signal acknowledgement and this business response are distinct. */
@XmlRootElement(name = "Response")
@XmlAccessorType(XmlAccessType.FIELD)
public class CascadeGuardResult {
    @XmlElement(name = "CmdType")
    private String command = "DeviceControl";
    @XmlElement(name = "SN")
    private String serial;
    @XmlElement(name = "DeviceID")
    private String target;
    @XmlElement(name = "Result")
    private String result;

    public CascadeGuardResult() {}
    CascadeGuardResult(String serial, String target, String result) {
        this.serial = serial;
        this.target = target;
        this.result = result;
    }
}
