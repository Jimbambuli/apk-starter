//! System properties as crabbyavif asks for them: none is set.

pub mod system_properties {
    /// The value of a property.
    pub fn read(_name: &str) -> Result<Option<String>, ()> {
        Ok(None)
    }

    /// The value of a property that is a truth value.
    pub fn read_bool(_name: &str, default: bool) -> Result<bool, ()> {
        Ok(default)
    }
}
