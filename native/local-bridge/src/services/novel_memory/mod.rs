pub mod api;
pub mod compiler;
pub mod model;
mod projection;
pub mod store;

#[cfg(test)]
mod tests;
#[cfg(test)]
mod tests_projection;

pub use api::routes_with_home;

pub use api::NOVEL_ROLE_HEADER;

#[cfg(test)]
mod tests_source_lifecycle;
